package com.chargekg.app.car

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import com.chargekg.app.domain.Battery
import com.chargekg.app.domain.DRIVE_SPEED
import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.Mark
import com.chargekg.app.domain.ROAD_FACTOR
import com.chargekg.app.domain.SANE_CAPACITY
import com.chargekg.app.domain.Usage
import com.chargekg.app.domain.metersBetween
import com.chargekg.app.domain.per100
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs

enum class CarLink {
    /** Не подключали. */
    NONE,

    /** На экране системный вопрос о доступе. */
    ASKING,

    /** Доступ есть, но машина ещё не проснулась и чисел не отдаёт. */
    WAKING,
    LIVE,

    /** В машине выключена отладка. */
    OFF,
    DENIED,

    /** Связь есть, а заряд эта модель по известным адресам не отдаёт. */
    NO_DATA,
}

data class CarState(
    /** Приложение запущено на экране машины. */
    val inCar: Boolean = false,
    val link: CarLink = CarLink.NONE,
    val capacityKwh: Double = DEFAULT_CAPACITY,
    val per100: Double = DEFAULT_PER_100,
    /** null — неизвестен или устарел. */
    val percent: Double? = null,
    /** Ёмкость и расход — наша догадка: их не называли ни человек, ни машина. */
    val guessed: Boolean = true,
    /** Расход посчитан по стольким километрам своих поездок. */
    val measuredKm: Int = 0,
    /** Запас хода с приборки машины; null — она его не отдала. */
    val dashKm: Int? = null,
    /** Спрашивать машину самим: так всегда, пока её не отключили. */
    val auto: Boolean = false,
    /** Что машина ответила вместо заряда. */
    val answer: String = "",
) {
    val battery: Battery? get() = percent?.let { Battery(it, capacityKwh, per100) }
    val live: Boolean get() = link == CarLink.LIVE
}

const val DEFAULT_CAPACITY = 60.0
const val DEFAULT_PER_100 = 18.0

/** Указанному вручную заряду верим столько: за ночь машину могли зарядить. */
private const val MANUAL_TTL_MS = 12 * 3_600_000L

/** Ответа машины хватает на столько — дальше он уже прошлое. */
private const val LIVE_TTL_MS = 120_000L

/** Простояли у станции столько — это была зарядка. */
private const val STAY_MS = 60_000L

/** Отъехали от места стоянки на столько. С запасом на ошибку спутников. */
private const val LEFT_M = 100.0

/** Точек не было дольше — приложение закрывали, и часть пути мы не видели. */
private const val GAP_MS = 60_000L

/** Короче этого разрыв не считаем поездкой, а точку хуже — местом. */
private const val GAP_MIN_M = 300.0
private const val GAP_ACCURACY_M = 100f

/** Больше между соседними точками не проехать: это спутники нашлись. */
private const val STEP_MAX_M = 2_000.0

/** Реже пишем на диск: точки идут раз в секунду. */
private const val SAVE_STEP = 0.5

private const val WAKE_TRIES = 5

/**
 * Заряд машины. В самой машине он приходит от неё; на телефоне его указывает
 * человек, а дальше заряд убывает по мере езды. На сервер ничего не уходит.
 */
class CarStore(
    context: Context,
    inCar: Boolean = BydCar.isHere,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Время с запуска устройства: его, в отличие от часов, не переводят. */
    private val uptime: () -> Long = SystemClock::elapsedRealtime,
    private val wakeMs: Long = 3_000L,
    private val deleteKey: () -> Unit = { KeystoreAdbKey.delete() },
    private val open: () -> BydCar = { BydCar(AdbShell(KeystoreAdbKey())) },
) {
    private val prefs = context.applicationContext.getSharedPreferences("car", Context.MODE_PRIVATE)
    private val reading = Mutex()
    private var car: BydCar? = null
    private var liveAt = 0L
    private var usage = loadUsage()

    /** Где машина была в последний раз; time = null — ещё до перезапуска. */
    private class Fix(val at: LatLng, val time: Long?)

    private var place: Fix? = loadPlace()
    private var saved = Double.NaN

    private val _state = MutableStateFlow(
        CarState(
            inCar = inCar,
            capacityKwh = prefs.getFloat(KEY_CAPACITY, DEFAULT_CAPACITY.toFloat()).toDouble(),
            per100 = prefs.getFloat(KEY_PER_100, DEFAULT_PER_100.toFloat()).toDouble(),
            percent = manualPercent(),
            guessed = !prefs.contains(KEY_CAPACITY),
            auto = inCar && !prefs.getBoolean(KEY_DISCONNECTED, false),
        )
    )
    val state: StateFlow<CarState> = _state.asStateFlow()

    private fun manualPercent(): Double? {
        val age = clock() - prefs.getLong(KEY_AT, 0L)
        return if (age in 0..MANUAL_TTL_MS && prefs.contains(KEY_PERCENT)) {
            prefs.getFloat(KEY_PERCENT, 0f).toDouble()
        } else null
    }

    /** [percent] = null — заряд не указали, запоминаем только ёмкость и расход. */
    fun setManual(percent: Double?, capacityKwh: Double, per100: Double) {
        val old = _state.value
        val tuned = capacityKwh != old.capacityKwh || per100 != old.per100
        prefs.edit {
            if (tuned) {
                putFloat(KEY_CAPACITY, capacityKwh.toFloat())
                putFloat(KEY_PER_100, per100.toFloat())
            }
            if (percent != null) {
                putLong(KEY_AT, clock())
                // Указали уже на стоянке — значит, знают, что говорят.
                forgetStop()
            }
        }
        _state.update {
            it.copy(
                percent = percent ?: it.percent,
                capacityKwh = capacityKwh,
                per100 = per100,
                guessed = it.guessed && !tuned,
            )
        }
        if (percent != null) {
            // Место, где машина была давно, к новому числу не относится.
            place = place?.takeIf { it.time != null && uptime() - it.time <= GAP_MS }
            save(percent)
        }
    }

    /** Больше не показывать заряд; машину, если она подключена, отключить. */
    suspend fun forget() = reading.withLock {
        prefs.edit { clearPercent().remove(KEY_USAGE).putBoolean(KEY_DISCONNECTED, true) }
        usage = Usage()
        disconnect()
        withContext(Dispatchers.IO) {
            runCatching(deleteKey).onFailure { Log.w(TAG, "ключ не удалён", it) }
        }
        _state.update { it.copy(percent = null, dashKm = null, measuredKm = 0, link = CarLink.NONE, auto = false, answer = "") }
    }

    /** Указанный вручную заряд за ночь устаревает, даже если приложение не закрывали. */
    fun expire() {
        if (_state.value.live || _state.value.percent == null) return
        if (clock() - prefs.getLong(KEY_AT, 0L) !in 0..MANUAL_TTL_MS) drop()
    }

    /**
     * Машина теперь здесь: указанный вручную заряд убывает сам. Путь, который
     * проехали с закрытым приложением, оцениваем по прямой.
     */
    fun moved(at: LatLng, timeMs: Long, speed: Float, accuracyM: Float) {
        val last = place
        if (last?.time != null && timeMs < last.time) return
        val gap = last?.time == null || timeMs - last.time > GAP_MS
        // После перерыва телефон сначала отдаёт старую или грубую точку.
        if (gap && (accuracyM > GAP_ACCURACY_M || uptime() - timeMs > GAP_MS)) return
        checkStop(at)
        place = Fix(at, timeMs)
        if (last == null) return
        val step = metersBetween(last.at, at)
        when {
            gap -> if (step >= GAP_MIN_M) travelled(step * ROAD_FACTOR)
            speed >= DRIVE_SPEED && step < STEP_MAX_M -> travelled(step)
        }
    }

    private fun travelled(meters: Double) {
        val now = _state.value
        val battery = now.battery ?: return
        if (now.live) return
        val left = (battery.percent - meters / 1000 * battery.per100 / battery.capacityKwh).coerceAtLeast(0.0)
        _state.update { it.copy(percent = left) }
        if (abs(left - saved) < SAVE_STEP) return
        save(left)
    }

    /** Заряд и место пишутся вместе: без места не понять, сколько проехали потом. */
    private fun save(percent: Double) {
        saved = percent
        val at = place?.at
        prefs.edit {
            putFloat(KEY_PERCENT, percent.toFloat())
            if (at == null) remove(KEY_LAT).remove(KEY_LNG)
            else putFloat(KEY_LAT, at.lat.toFloat()).putFloat(KEY_LNG, at.lng.toFloat())
        }
    }

    /**
     * Приехали на станцию. Запись переживает выгрузку приложения: у зарядки
     * телефон чаще всего убирают в карман.
     */
    fun arrived() {
        val at = place?.at ?: return
        if (_state.value.live || _state.value.percent == null) return
        prefs.edit {
            putLong(KEY_STOP_AT, clock())
            putFloat(KEY_STOP_LAT, at.lat.toFloat())
            putFloat(KEY_STOP_LNG, at.lng.toFloat())
        }
    }

    /** Постояли у станции — скорее всего зарядились, и прежнее число неверно. */
    private fun checkStop(at: LatLng) {
        if (!prefs.contains(KEY_STOP_AT)) return
        val stop = LatLng(prefs.getFloat(KEY_STOP_LAT, 0f).toDouble(), prefs.getFloat(KEY_STOP_LNG, 0f).toDouble())
        when {
            clock() - prefs.getLong(KEY_STOP_AT, 0L) >= STAY_MS ->
                if (_state.value.live) prefs.edit { forgetStop() } else drop()
            metersBetween(stop, at) > LEFT_M -> prefs.edit { forgetStop() }
        }
    }

    private fun drop() {
        prefs.edit { clearPercent() }
        _state.update { it.copy(percent = null) }
    }

    private fun SharedPreferences.Editor.clearPercent() =
        remove(KEY_PERCENT).remove(KEY_AT).remove(KEY_LAT).remove(KEY_LNG).forgetStop()

    private fun SharedPreferences.Editor.forgetStop() =
        remove(KEY_STOP_AT).remove(KEY_STOP_LAT).remove(KEY_STOP_LNG)

    /**
     * Подключиться к машине. В первый раз система спросит о доступе, дальше
     * ключу верят молча. Если машину отключали, это подключает её снова.
     */
    suspend fun connect() {
        prefs.edit { remove(KEY_DISCONNECTED) }
        _state.update { it.copy(link = CarLink.ASKING, auto = true) }
        reading.withLock {
            var link = read(ask = true)
            // Только что включённая машина отдаёт нули ещё несколько секунд.
            for (i in 1..WAKE_TRIES) {
                if (link != CarLink.NO_DATA) break
                _state.update { it.copy(link = CarLink.WAKING) }
                delay(wakeMs)
                link = read(ask = false)
            }
            settle(link)
        }
    }

    suspend fun poll() = reading.withLock { settle(read(ask = false)) }

    private suspend fun read(ask: Boolean): CarLink = withContext(Dispatchers.IO) {
        try {
            val source = car ?: open().also { car = it }
            val answer = source.read(ask)
            if (answer == null) noData(source.answer) else {
                accept(answer)
                CarLink.LIVE
            }
        } catch (e: AdbOffException) {
            CarLink.OFF
        } catch (e: AdbDeniedException) {
            CarLink.DENIED
        } catch (e: IOException) {
            Log.w(TAG, "машина не ответила", e)
            noData(e.message ?: e.javaClass.simpleName)
        } catch (e: java.security.GeneralSecurityException) {
            Log.w(TAG, "ключ недоступен", e)
            noData(e.toString())
        } catch (e: java.security.ProviderException) {
            // Так хранилище ключей сообщает о поломках в прошивке.
            Log.w(TAG, "хранилище ключей не работает", e)
            noData(e.toString())
        }
    }

    private fun noData(answer: String): CarLink {
        _state.update { it.copy(answer = answer) }
        return CarLink.NO_DATA
    }

    private fun settle(link: CarLink) {
        if (link == CarLink.LIVE) return
        // Один пропущенный ответ в дороге — не повод убирать заряд с экрана.
        if (_state.value.live && uptime() - liveAt < LIVE_TTL_MS) return
        _state.update { it.copy(link = link, percent = if (it.live) null else it.percent, dashKm = null) }
    }

    private fun accept(r: CarReading) {
        liveAt = uptime()
        // Машина знает точнее; иначе после перезапуска всплыло бы старое число.
        if (prefs.contains(KEY_PERCENT)) prefs.edit { clearPercent() }
        val capacity = r.remainKwh
            // На малом заряде деление усиливает ошибку округления.
            ?.takeIf { r.percent >= 20 }
            ?.let { it / r.percent * 100 }
            ?.takeIf { it in SANE_CAPACITY }
        if (capacity != null && (_state.value.guessed || abs(capacity - _state.value.capacityKwh) > 1)) {
            prefs.edit { putFloat(KEY_CAPACITY, capacity.toFloat()) }
        }
        val per100 = r.odometer?.let { now ->
            val next = usage + Mark(now.km, r.percent, clock())
            if (next != usage) {
                usage = next
                prefs.edit { putString(KEY_USAGE, next.encode()) }
            }
            next.per100(capacity ?: _state.value.capacityKwh, usual = now.per100 ?: DEFAULT_PER_100)
        }
        _state.update {
            it.copy(
                link = CarLink.LIVE,
                percent = r.percent,
                capacityKwh = capacity ?: it.capacityKwh,
                per100 = per100 ?: it.per100,
                measuredKm = usage.km.toInt(),
                dashKm = r.rangeKm,
                guessed = it.guessed && capacity == null,
            )
        }
    }

    /** Приложение ушло с экрана — соединение держать незачем. */
    suspend fun pause() = reading.withLock {
        val now = _state.value
        if (!now.live && now.percent != null) save(now.percent)
        disconnect()
    }

    private suspend fun disconnect() = withContext(Dispatchers.IO) {
        car?.close()
        car = null
    }

    private fun loadPlace(): Fix? = if (!prefs.contains(KEY_LAT)) null else
        Fix(LatLng(prefs.getFloat(KEY_LAT, 0f).toDouble(), prefs.getFloat(KEY_LNG, 0f).toDouble()), null)

    private fun loadUsage(): Usage =
        runCatching { prefs.getString(KEY_USAGE, null)?.let(Usage::decode) }.getOrNull() ?: Usage()

    private companion object {
        const val TAG = "CarStore"
        const val KEY_PERCENT = "percent"
        const val KEY_AT = "percent_at"
        const val KEY_CAPACITY = "capacity"
        const val KEY_PER_100 = "per100"
        const val KEY_DISCONNECTED = "disconnected"
        const val KEY_USAGE = "usage"
        const val KEY_LAT = "lat"
        const val KEY_LNG = "lng"
        const val KEY_STOP_AT = "stop_at"
        const val KEY_STOP_LAT = "stop_lat"
        const val KEY_STOP_LNG = "stop_lng"

        inline fun SharedPreferences.edit(change: SharedPreferences.Editor.() -> Unit) =
            edit().apply(change).apply()
    }
}
