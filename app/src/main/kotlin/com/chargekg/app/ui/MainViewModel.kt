package com.chargekg.app.ui

import android.app.Application
import android.location.Location
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.chargekg.app.car.CarState
import com.chargekg.app.container
import com.chargekg.app.data.ApiException
import com.chargekg.app.data.NearestResult
import com.chargekg.app.data.Network
import com.chargekg.app.data.Place
import com.chargekg.app.data.Prefs
import com.chargekg.app.data.Station
import com.chargekg.app.data.StationsState
import com.chargekg.app.data.ThemeMode
import com.chargekg.app.domain.DRIVE_SPEED
import com.chargekg.app.domain.Filters
import com.chargekg.app.domain.HeadingTracker
import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.Reach
import com.chargekg.app.domain.Route
import com.chargekg.app.domain.TRIP_END_MS
import com.chargekg.app.domain.TripDetector
import com.chargekg.app.domain.metersBetween
import com.chargekg.app.util.NavApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Точка отсчёта для списка ближайших: место человека или центр карты. */
data class Anchor(val lat: Double, val lng: Double, val fromUser: Boolean)

sealed interface NearestState {
    data object Idle : NearestState
    data object Loading : NearestState
    data class Ready(val result: NearestResult) : NearestState
    /** Нет связи — объясняется своими словами, а не английским текстом OkHttp. */
    data object Offline : NearestState
    data class Failed(val message: String) : NearestState
}

/**
 * Поездка. Без [station] — просто едем; без [route] — дорога ещё не построена
 * или сервер не ответил, и тогда [leftM] — расстояние по прямой.
 */
data class Drive(
    val station: Station? = null,
    val route: Route? = null,
    val leftM: Int = 0,
    val leftS: Int = 0,
    /** Станцию выбрало приложение: поехали в другую сторону — выберет заново. */
    val auto: Boolean = false,
)

/** Осталось столько — приехали, даже если машина ещё катится. */
private const val ARRIVE_M = 20

/**
 * Станция во дворе или спутники ошиблись: дорога к ней кончилась либо машина
 * встала — в этих пределах тоже приехали.
 */
private const val ARRIVE_NEAR_M = 50
private const val ARRIVE_STOP_MS = 5_000L

/** Отъехали от станции на столько — значит, едем дальше. */
private const val LEAVE_M = 60

/** Простояли столько — это была зарядка, и дальше уже новая поездка. */
private const val STAY_MS = 60_000L

/** Станция так близко — человек уже на ней, и везти его туда не нужно. */
private const val AT_STATION_M = 150

/** Дальше этого от линии — водитель поехал другой дорогой. */
private const val OFF_ROUTE_M = 60.0

/** Чаще маршрут не перестраиваем. */
private const val REROUTE_MS = 10_000L

/** Едем против линии столько — значит, она ведёт назад, и дорога нужна новая. */
private const val AGAINST_MS = 3_000L

/** Как часто в поездке узнаём занятость станции: у самой сети и у сервера. */
private const val LIVE_MS = 60_000L
private const val STATUS_MS = 180_000L

/** Как часто спрашиваем заряд у машины. */
private const val CAR_DRIVE_MS = 10_000L
private const val CAR_IDLE_MS = 30_000L

/** Станцию, выбранную раньше, целью поездки уже не считаем. */
private const val TARGET_MS = 30 * 60_000L

class MainViewModel(
    app: Application,
    private val saved: SavedStateHandle,
) : AndroidViewModel(app) {
    private val container = app.container

    val stations: StateFlow<StationsState> = container.repository.state
    val prefs: StateFlow<Prefs> = container.settings.state

    val car: StateFlow<CarState> = container.car.state

    private val _nearest = MutableStateFlow<NearestState>(NearestState.Idle)
    val nearest: StateFlow<NearestState> = _nearest.asStateFlow()

    private val _userLocation = MutableStateFlow<Location?>(null)
    val userLocation: StateFlow<Location?> = _userLocation.asStateFlow()

    // Выбранная станция лежит в SavedStateHandle: после смерти процесса
    // человек возвращается к открытой карточке, а не к голой карте.
    val selected: StateFlow<String?> = saved.getStateFlow(KEY_SELECTED, null)

    private val _drive = MutableStateFlow<Drive?>(null)
    val drive: StateFlow<Drive?> = _drive.asStateFlow()

    private val _arrived = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val arrived: SharedFlow<Unit> = _arrived.asSharedFlow()

    private val trip = TripDetector()
    private val heading = HeadingTracker()
    private var againstSince: Long? = null
    private var routeJob: Job? = null
    private var routeAskedAt = 0L

    /** Занятость цели в общем списке, когда её смотрели в последний раз. */
    private var known: Station? = null
    private var liveAskedAt = 0L
    private var statusAskedAt = 0L

    /** Поездка, которая кончилась у станции: проедут мимо — продолжится. */
    private var arrivedBy: Drive? = null

    /** Предыдущий запрос ближайших отменяется: иначе ответы приходят вразнобой. */
    private var nearestJob: Job? = null

    init {
        viewModelScope.launch {
            container.repository.loadFromCache()
            container.repository.refresh()
        }
        viewModelScope.launch { stations.collect { syncStation() } }
    }

    /**
     * Занятость цели меняется, пока едем. Найденную нами станцию, которую
     * заняли, меняем на другую; выбранную человеком — только показываем.
     */
    private fun syncStation() {
        val drive = _drive.value ?: return
        val target = drive.station ?: return
        val fresh = station(target.id) ?: return
        // Список мог быть старше ответа, по которому станцию выбрали: берём из
        // него только то, что изменилось уже в пути.
        val before = known
        if (before != null && fresh.free == before.free && fresh.busy == before.busy &&
            fresh.offline == before.offline
        ) return
        known = fresh
        val now = target.copy(
            free = fresh.free, busy = fresh.busy, offline = fresh.offline,
            total = fresh.total, statusStale = fresh.statusStale,
        )
        _drive.value = drive.copy(station = now)
        val here = _userLocation.value ?: return
        val taken = now.free == 0 && target.free != 0
        // Занятость устарела — ещё не значит, что порты заняли: подождём новую.
        if (drive.auto && now.free != null && (taken || !prefs.value.filters.matches(now))) {
            routeJob?.cancel()
            findStation(here)
        }
    }

    private fun refreshTarget(station: Station, now: Long) {
        if (now - liveAskedAt >= LIVE_MS) {
            liveAskedAt = now
            station.network?.let { refreshLive(setOf(it)) }
        }
        if (now - statusAskedAt >= STATUS_MS) {
            statusAskedAt = now
            refresh()
        }
    }

    /** О доступе к машине спрашиваем сами, но не чаще раза за запуск. */
    private var carAsked = false

    /** Пока приложение на экране машины, спрашивать у неё заряд. */
    suspend fun watchCar() {
        // Отдельно от опроса: системный вопрос закрывает нас, и опрос прервётся.
        if (!carAsked && car.value.auto) {
            carAsked = true
            connectCar()
        }
        try {
            while (true) {
                container.car.expire()
                if (car.value.auto) container.car.poll()
                delay(if (_drive.value != null) CAR_DRIVE_MS else CAR_IDLE_MS)
            }
        } finally {
            withContext(NonCancellable) { container.car.pause() }
        }
    }

    fun connectCar() = viewModelScope.launch { container.car.connect() }

    fun forgetCar() = viewModelScope.launch { container.car.forget() }

    fun setCharge(percent: Double?, capacityKwh: Double, per100: Double) =
        container.car.setManual(percent, capacityKwh, per100)

    /** Сообщить серверу о запуске; место — если человек дал к нему доступ. */
    fun sayHello(location: Location?) {
        viewModelScope.launch {
            container.presence.hello(location?.let { Place(it.latitude, it.longitude, it.accuracy) })
        }
    }

    /**
     * Спросить занятость у самих сетей. Запрос живёт сам по себе: карту
     * продолжают двигать, и отменять из-за этого начатое незачем.
     */
    fun refreshLive(networks: Set<Network>) {
        container.charge24.paused =
            _drive.value != null || (_userLocation.value?.speed ?: 0f) >= DRIVE_SPEED
        viewModelScope.launch { container.liveUpdater.refresh(networks) }
    }

    fun refresh() = viewModelScope.launch { container.repository.refresh() }

    /** Вернулись на экран: устаревшую занятость убрать и спросить новую. */
    fun resume() = viewModelScope.launch { container.repository.resume() }

    fun select(id: String?) {
        saved[KEY_SELECTED] = id
        if (id != null) aim(id)
    }

    /** Выбранная станция — цель поездки: закрытие карточки цель не снимает. */
    private fun aim(id: String) {
        arrivedBy = null
        val station = station(id)
        val here = _userLocation.value
        // Карточку открывают и у самой станции, когда зарядились и уезжают.
        if (station != null && here != null && airM(here, station) <= AT_STATION_M) {
            saved[KEY_TARGET] = null
            return
        }
        saved[KEY_TARGET] = id
        saved[KEY_TARGET_AT] = System.currentTimeMillis()
        val drive = _drive.value
        if (drive == null) {
            trip.unmute()
        } else if (station != null && here != null && drive.station?.id != id) {
            driveTo(station, here)
        } else if (drive.auto) {
            // Согласился с нашим выбором — дальше станцию сами не меняем.
            _drive.value = drive.copy(auto = false)
        }
    }

    /** Человек двигает карту — сами в поездку пока не переключаемся. */
    fun mapTouched() = trip.restart()

    fun stopDrive() {
        arrivedBy = null
        routeJob?.cancel()
        _drive.value = null
        saved[KEY_TARGET] = null
        trip.mute()
    }

    private fun onMove(here: Location) {
        val now = here.elapsedRealtimeNanos / 1_000_000
        val driving = trip.onFix(now, if (here.hasSpeed()) here.speed else null, here.accuracy)
        val drive = _drive.value
        val past = arrivedBy
        if (drive == null && past?.station != null) {
            if (trip.idleMs(now) < STAY_MS) {
                if (here.speed >= DRIVE_SPEED && airM(here, past.station) > LEAVE_M) goOn(past, past.station, here)
                return
            }
            arrivedBy = null
        }
        when {
            drive == null -> if (driving) {
                val station = target()
                if (station != null) {
                    driveTo(station, here)
                } else {
                    _drive.value = Drive()
                    findStation(here)
                }
            }
            drive.station != null -> advance(drive, drive.station, here, now)
            // Ехали без цели и встали: экран больше незачем держать включённым.
            trip.idleMs(now) > TRIP_END_MS -> _drive.value = null
            mayAsk(now) -> findStation(here)
        }
    }

    private fun mayAsk(now: Long) = routeJob?.isActive != true && now - routeAskedAt >= REROUTE_MS

    /**
     * Ближайшая станция по ходу движения. Сервер ведёт машину по курсу до
     * первого места, где можно свернуть, и считает дороги уже оттуда.
     */
    private fun findStation(here: Location, except: String? = null) {
        val filters = prefs.value.filters
        if (filters.excludesEverything) return
        routeAskedAt = here.elapsedRealtimeNanos / 1_000_000
        routeJob = viewModelScope.launch {
            val found = try {
                container.api.nearest(here.latitude, here.longitude, filters, bearing = course(here))
            } catch (_: IOException) {
                return@launch
            }
            // У какой стоим или только что проехали — та не нужна.
            val near = container.repository.withLive(found.stations)
                .filter { it.id != except && airM(here, it) > AT_STATION_M && filters.matches(it) }
            // Куда не хватит заряда, туда не ведём, если есть куда ещё.
            // Занятость неизвестна — станция годится, а вот заведомо занятая нет.
            val battery = car.value.battery
            val station = near.minByOrNull {
                val far = battery?.arrivalAt(it, here)?.reach?.let { r -> r == Reach.RISK || r == Reach.NO }
                (if (far == true) 2 else 0) + (if (it.free == 0) 1 else 0)
            } ?: return@launch
            val drive = _drive.value ?: return@launch
            if (drive.station != null && !drive.auto) return@launch
            val now = _userLocation.value ?: here
            if (drive.station?.id == station.id) {
                _drive.value = drive.copy(station = station)
                askRoute(station, now)
            } else {
                driveTo(station, now, auto = true)
            }
        }
    }

    /** Курс для сервера: с ним дорога начнётся вперёд, а не разворотом. */
    private fun course(here: Location): Int? = heading.course(here.elapsedRealtimeNanos / 1_000_000)

    /** Маршрут построили до того, как узнали курс, либо водитель развернулся. */
    private fun goesBack(drive: Drive, here: Location, now: Long): Boolean {
        val course = heading.course(now)?.takeIf { heading.moving(now) } ?: return false
        if (drive.route?.against(here.toLatLng(), course.toFloat()) != true) {
            againstSince = null
            return false
        }
        val since = againstSince ?: now.also { againstSince = it }
        return now - since >= AGAINST_MS
    }

    private fun target(): Station? {
        val id = saved.get<String>(KEY_TARGET) ?: return null
        val age = System.currentTimeMillis() - (saved.get<Long>(KEY_TARGET_AT) ?: 0L)
        return if (age in 0..TARGET_MS) station(id) else null
    }

    private fun driveTo(station: Station, here: Location, auto: Boolean = false) {
        routeJob?.cancel()
        known = station(station.id)
        _drive.value = Drive(station, leftM = airM(here, station), auto = auto)
        askRoute(station, here)
    }

    private fun advance(drive: Drive, station: Station, here: Location, now: Long) {
        refreshTarget(station, now)
        val air = airM(here, station)
        val progress = drive.route?.progress(here.toLatLng())
        val roadEnded = progress != null && progress.offM <= OFF_ROUTE_M && progress.roadM <= ARRIVE_M
        if (air <= ARRIVE_M || air <= ARRIVE_NEAR_M && (roadEnded || trip.idleMs(now) >= ARRIVE_STOP_MS)) {
            arrive(drive)
            return
        }
        _drive.value = if (progress == null) drive.copy(leftM = air)
        else drive.copy(leftM = progress.leftM, leftS = progress.leftS)
        val lost = progress == null || progress.offM > maxOf(OFF_ROUTE_M, here.accuracy.toDouble()) ||
            goesBack(drive, here, now)
        if (lost && mayAsk(now)) if (drive.auto) findStation(here) else askRoute(station, here)
    }

    private fun arrive(drive: Drive) {
        routeJob?.cancel()
        _drive.value = null
        saved[KEY_TARGET] = null
        trip.restart()
        arrivedBy = drive
        container.car.arrived()
        _arrived.tryEmit(Unit)
    }

    /**
     * Проехали мимо. К станции, которую выбрал человек, ведём обратно: он мог
     * пропустить въезд. Найденную нами оставляем позади и ищем следующую.
     */
    private fun goOn(past: Drive, station: Station, here: Location) {
        arrivedBy = null
        if (past.auto) {
            _drive.value = Drive()
            findStation(here, except = station.id)
        } else {
            driveTo(station(station.id) ?: station, here)
        }
    }

    private fun askRoute(station: Station, here: Location) {
        routeAskedAt = here.elapsedRealtimeNanos / 1_000_000
        routeJob = viewModelScope.launch {
            val route = try {
                container.api.route(here.toLatLng(), LatLng(station.lat, station.lng), course(here))
            } catch (_: IOException) {
                // Нет связи или дороги — едем с прежней линией и спросим позже.
                return@launch
            }
            val drive = _drive.value ?: return@launch
            if (drive.station?.id != station.id) return@launch
            val left = route.progress((_userLocation.value ?: here).toLatLng())
            _drive.value = drive.copy(route = route, leftM = left.leftM, leftS = left.leftS)
        }
    }

    private fun Location.toLatLng() = LatLng(latitude, longitude)

    private fun airM(here: Location, station: Station): Int =
        metersBetween(here.toLatLng(), LatLng(station.lat, station.lng)).toInt()

    fun station(id: String): Station? = container.repository.station(id)

    /** В bearing кладётся курс для рисования: на стоянке он остаётся прежним. */
    fun setUserLocation(location: Location) {
        val last = _userLocation.value
        // Разовый запрос по таймауту отдаёт старую точку — машину, которая
        // уже уехала, она вернула бы назад.
        if (last != null && location.elapsedRealtimeNanos < last.elapsedRealtimeNanos) return
        heading.onFix(
            location.toLatLng(), location.elapsedRealtimeNanos / 1_000_000,
            reported = if (location.hasBearing()) location.bearing else null,
            speed = if (location.hasSpeed()) location.speed else null,
            accuracyM = location.accuracy,
        )
        _userLocation.value = Location(location).apply {
            bearing = heading.shown
        }
        container.car.moved(
            location.toLatLng(), location.elapsedRealtimeNanos / 1_000_000, location.speed, location.accuracy,
        )
        onMove(location)
    }

    fun setFilters(filters: Filters) {
        container.settings.setFilters(filters)
        // Станцию, которую нашли сами, подбираем под новый фильтр сразу; ту,
        // что выбрал человек, не трогаем.
        val drive = _drive.value ?: return
        val here = _userLocation.value ?: return
        if (drive.station != null && !drive.auto) return
        routeJob?.cancel()
        if (drive.station != null && !filters.matches(drive.station)) _drive.value = Drive()
        findStation(here)
    }

    fun setNav(nav: NavApp) = container.settings.setNav(nav)

    fun setTheme(theme: ThemeMode) = container.settings.setTheme(theme)

    fun setDynamicColor(enabled: Boolean) = container.settings.setDynamicColor(enabled)

    /** Сохраняет выбор; применяет его пересозданием активности. */
    fun setLanguage(tag: String) = container.settings.setLanguage(tag)

    /** Станции, прошедшие фильтр. Та же функция используется для запроса списка. */
    fun visible(state: StationsState, filters: Filters): List<Station> =
        state.stations.filter { filters.matches(it) }

    fun loadNearest(anchor: Anchor) {
        val filters = prefs.value.filters
        nearestJob?.cancel()
        // Пустой network= сервер понимает как «все сети»; при полностью
        // отключённых фильтрах список показал бы станции, которых нет на карте.
        if (filters.excludesEverything) {
            _nearest.value = NearestState.Ready(NearestResult(routed = false, stations = emptyList()))
            return
        }
        _nearest.value = NearestState.Loading
        nearestJob = viewModelScope.launch {
            try {
                val result = container.api.nearest(anchor.lat, anchor.lng, filters)
                // Прямой ответ сети свежее серверного — список не должен спорить с
                // меткой на карте.
                _nearest.value = NearestState.Ready(
                    result.copy(stations = container.repository.withLive(result.stations))
                )
            } catch (e: CancellationException) {
                // Запрос отменён следующим — состояние уже принадлежит тому.
                // Записать сюда Failed значило бы затереть его «Loading» или
                // ответ сообщением «StandaloneCoroutine was cancelled».
                throw e
            } catch (e: ApiException) {
                // Пояснение сервера по-русски — его и показываем.
                _nearest.value = NearestState.Failed(e.message.orEmpty())
            } catch (e: IOException) {
                _nearest.value = NearestState.Offline
            } catch (e: Exception) {
                _nearest.value = NearestState.Failed(
                    e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
                )
            }
        }
    }

    private companion object {
        const val KEY_SELECTED = "selected"
        const val KEY_TARGET = "target"
        const val KEY_TARGET_AT = "target_at"
    }
}
