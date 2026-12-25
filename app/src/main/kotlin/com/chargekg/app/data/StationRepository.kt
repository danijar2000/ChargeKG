package com.chargekg.app.data

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException

/** Откуда взяты станции, лежащие сейчас в [StationsState.stations]. */
enum class DataOrigin { NONE, CACHE, NETWORK }

/**
 * Что именно не получилось. Нужно, чтобы не показывать человеку сырой текст
 * исключения: он приходит от OkHttp по-английски и при выбранном русском
 * выглядит как чужой мусор в интерфейсе.
 */
sealed interface LoadError {
    /** Нет связи — самый частый случай, объясняется своими словами. */
    data object Offline : LoadError

    /** Всё остальное: ответ сервера или разбор. Текст осмысленный. */
    data class Message(val text: String) : LoadError
}

data class StationsState(
    val stations: List<Station> = emptyList(),
    val origin: DataOrigin = DataOrigin.NONE,
    val loading: Boolean = false,
    /** Последняя ошибка обновления; null — ошибок не было. */
    val error: LoadError? = null,
)

/**
 * Единственный источник станций для интерфейса.
 *
 * Порядок работы — сначала кэш, потом сеть: карта рисуется мгновенно, даже
 * если связи нет вовсе. Периодического опроса нет: приложение открывают на
 * минуту-две, и таймер только жёг бы трафик. Вернулись позже — [resume].
 *
 * Обновление идёт за `/v2/status` — там одни счётчики, и он в восемь с лишним
 * раз легче полного списка. Полный `/v2/stations` нужен, только когда состав
 * станций разошёлся: появился незнакомый идентификатор или у станции
 * изменилось число портов.
 */
class StationRepository(
    private val api: ChargeApi,
    private val cache: StationCache,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val _state = MutableStateFlow(StationsState())
    val state: StateFlow<StationsState> = _state.asStateFlow()

    /**
     * Обновление идёт одно за раз. Кнопка «Обновить» доступна и во время
     * стартовой загрузки: без замка медленная сеть скачивала бы полный список дважды,
     * а два прохода наперегонки переписывали бы состояние друг друга.
     */
    private val refreshing = Mutex()

    /** Когда сервер в последний раз подтвердил занятость. */
    private var freshAt = 0L

    /** Показать сохранённое. Вызывается один раз при старте, до сети. */
    suspend fun loadFromCache() {
        if (_state.value.stations.isNotEmpty()) return
        val body = cache.read() ?: return
        val parsed = try {
            parseStationsOffMain(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        _state.value = _state.value.copy(
            // Занятость из кэша обнуляется принудительно. Показать вчерашние
            // «3 свободно» как сегодняшние — соврать ровно там, ради чего
            // карту и открывают.
            stations = parsed.stations.map { it.withUnknownBusy() },
            origin = DataOrigin.CACHE,
        )
    }

    /**
     * Приложение снова на экране. Занятость, которой больше [STATUS_TTL_MS],
     * уже прошлое: сначала убираем её, потом спрашиваем новую — без связи
     * метки останутся серыми, а не вчерашними.
     */
    suspend fun resume() {
        if (expire() || _state.value.error != null) refresh()
    }

    @Synchronized
    private fun expire(): Boolean {
        if (_state.value.origin != DataOrigin.NETWORK || clock() - freshAt < STATUS_TTL_MS) return false
        // Прямые ответы сетей моложе трёх минут остаются. Источник становится
        // кэшем: при 304 занятость перечитается из файла, а не с экрана.
        _state.update { st ->
            st.copy(stations = withLive(st.stations.map { it.withUnknownBusy() }), origin = DataOrigin.CACHE)
        }
        return true
    }

    /**
     * Сходить за свежими данными. При 304 и при ошибке сети то, что уже
     * показано, остаётся на экране.
     */
    suspend fun refresh() {
        // Уже идёт — второй проход ничего нового не принесёт.
        if (!refreshing.tryLock()) return
        _state.update { it.copy(loading = true, error = null) }
        try {
            if (_state.value.stations.isEmpty()) {
                fetchFull()
            } else {
                fetchStatus()
            }
        } catch (e: CancellationException) {
            // Отмена — не ошибка: показывать её человеку нечего, а флаг
            // загрузки снять надо, иначе индикатор крутился бы вечно.
            _state.update { it.copy(loading = false) }
            throw e
        } catch (e: Exception) {
            // Битый ответ для человека
            // ничем не отличается от отсутствия связи — показанное остаётся.
            _state.update { it.copy(loading = false, error = toLoadError(e)) }
            expire()
        } finally {
            refreshing.unlock()
        }
    }

    private suspend fun fetchFull(etag: String? = cache.etag) {
        when (val fetch = api.stations(etag)) {
            is StationsFetch.NotModified -> {
                // Тела нет, но сервер подтвердил, что слепок тот же — значит
                // занятость В КЭШЕ актуальна. Перечитать его обязательно:
                // на экране сейчас может лежать копия с намеренно обнулённой
                // занятостью, и одной сменой origin её не воскресить.
                val stations = if (_state.value.origin == DataOrigin.NETWORK &&
                    _state.value.stations.isNotEmpty()
                ) {
                    _state.value.stations
                } else {
                    readCachedStations()
                }
                if (stations == null) {
                    // ETag есть, а файла нет или он битый. Поверить 304 значило
                    // бы остаться с пустой картой до смены слепка на сервере:
                    // каждый следующий запрос снова получал бы 304. Забываем
                    // ETag и берём список целиком.
                    if (etag == null) throw IOException("304 без условного запроса")
                    cache.clear()
                    fetchFull(etag = null)
                    return
                }
                publish(stations)
            }

            is StationsFetch.Fresh -> {
                val parsed = parseStationsOffMain(fetch.body)
                cache.write(fetch.body, fetch.etag)
                // Сохранённая занятость относилась к прежнему составу станций —
                // с новым списком её ETag подтверждал бы чужие числа.
                cache.clearStatus()
                publish(parsed.stations)
            }
        }
    }

    private suspend fun fetchStatus() {
        val statuses = when (val fetch = api.status(cache.statusEtag)) {
            is StatusFetch.Unsupported -> {
                // Сервер старее приложения: маршрута ещё нет. Молча берём
                // полный список — человеку об этом знать незачем.
                fetchFull()
                return
            }

            is StatusFetch.NotModified -> {
                // Сервер подтвердил тот же слепок занятости, значит лежащий
                // рядом файл — сегодняшний. Без него показанное осталось бы с
                // обнулённой занятостью после холодного старта.
                readCachedStatus() ?: run {
                    // Файла нет или он битый — ETag ему больше не верим.
                    cache.clearStatus()
                    fetchFull()
                    return
                }
            }

            is StatusFetch.Fresh -> {
                cache.writeStatus(fetch.body, fetch.etag)
                parseStatusOffMain(fetch.body)
            }
        }

        val byId = statuses.associateBy { it.id }
        val current = _state.value.stations
        // Расхождение состава: незнакомый идентификатор или изменившееся число
        // портов. Накладывать занятость на чужой список нельзя — кольцо метки
        // рисовалось бы по старому количеству, молча и неделями.
        val diverged = byId.size != current.size ||
            current.any { byId[it.id]?.total != it.total }
        if (diverged) {
            fetchFull()
            return
        }

        val updated = current.map { st -> byId[st.id]?.let { st.withStatus(it) } ?: st }
        publish(updated)
    }

    // Полный ответ — пять сотен станций. Разбор на
    // главном потоке ронял кадры ровно на холодном старте, когда карта
    // рисуется впервые.
    private suspend fun parseStationsOffMain(body: ByteArray) =
        withContext(Dispatchers.Default) { parseStations(body) }

    private suspend fun parseStatusOffMain(body: ByteArray) =
        withContext(Dispatchers.Default) { parseStatus(body) }

    /** Станции из файла; null — файла нет или разобрать его не удалось. */
    private suspend fun readCachedStations(): List<Station>? {
        val body = cache.read() ?: return null
        return try {
            parseStationsOffMain(body).stations
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readCachedStatus(): List<StationStatus>? {
        val body = cache.readStatus() ?: return null
        return try {
            parseStatusOffMain(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    // --- Занятость прямо от сетей ---------------------------------------------

    private class LiveBatch(val at: Long, val states: Map<String, PortState>)

    /** Последний прямой ответ каждой сети. Под замком вместе с публикацией. */
    private val live = HashMap<Network, LiveBatch>()

    /**
     * Занятость, полученная телефоном от самой сети. Она свежее серверной —
     * та обновляется раз в пять минут, — поэтому ложится поверх неё и держится
     * [LIVE_TTL_MS]: иначе ближайшее обновление с сервера откатило бы метку к
     * прошлому.
     */
    @Synchronized
    fun applyLive(network: Network, states: Map<String, PortState>) {
        live[network] = LiveBatch(clock(), states)
        _state.update { it.copy(stations = withLive(it.stations)) }
    }

    @Synchronized
    private fun publish(stations: List<Station>) {
        freshAt = clock()
        _state.value = StationsState(withLive(stations), DataOrigin.NETWORK, loading = false)
    }

    /**
     * Наложить прямые ответы сетей. Станция пересчитывается, только если
     * известны все её порты: счёт по половине портов выглядел бы точным и врал.
     */
    @Synchronized
    fun withLive(stations: List<Station>): List<Station> {
        val now = clock()
        live.values.removeAll { now - it.at > LIVE_TTL_MS }
        if (live.isEmpty()) return stations
        return stations.map { st ->
            val states = live[st.network]?.states ?: return@map st
            val ports = st.connectors.mapNotNull { states[it.id] }
            if (ports.isEmpty() || ports.size != st.connectors.size) return@map st
            st.copy(
                free = ports.count { it == PortState.FREE },
                busy = ports.count { it == PortState.BUSY },
                offline = ports.count { it == PortState.OFFLINE },
                statusStale = false,
            )
        }
    }

    fun station(id: String): Station? = _state.value.stations.firstOrNull { it.id == id }

    private fun toLoadError(e: Exception): LoadError = when (e) {
        // ApiException несёт пояснение сервера по-русски — его и показываем.
        is ApiException -> LoadError.Message(e.message.orEmpty())
        // Любая сетевая поломка для человека — «нет связи»: обрыв при смене
        // сети, captive portal в кафе, неверное время на телефоне (SSL). Её
        // английский текст из OkHttp ему ничего не скажет.
        is IOException -> LoadError.Offline
        else -> LoadError.Message(e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName)
    }

    private companion object {
        const val LIVE_TTL_MS = 3 * 60_000L

        /** Сервер сам обходит сети раз в пять минут. */
        const val STATUS_TTL_MS = 5 * 60_000L
    }
}
