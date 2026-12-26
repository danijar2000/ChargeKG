package com.chargekg.app.ui

import android.Manifest
import android.location.Location
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalConfiguration
import com.chargekg.app.domain.LatLng
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.chargekg.app.R
import com.chargekg.app.container
import com.chargekg.app.data.DataOrigin
import com.chargekg.app.data.LoadError
import com.chargekg.app.domain.GROUP_DIAMETER_M
import com.chargekg.app.domain.SPLIT_ZOOM
import com.chargekg.app.domain.distanceM
import com.chargekg.app.update.UpdateChecker
import com.chargekg.app.util.getLocationOnce
import com.chargekg.app.util.hasLocationPermission
import com.chargekg.app.util.lastKnownLocation
import com.chargekg.app.util.locationUpdates
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.TileSystem

/** Какая панель открыта поверх карты. Роутер не нужен: экранов семь. */
private enum class Panel { NONE, STATION, NEAREST, FILTERS, SETTINGS, ABOUT, CAR }

/** Зум «вокруг меня»: видно свой район и ближайшие зарядки, а не весь город. */
private const val ME_ZOOM = 15.0

/** Зум выбранной станции: видно её и соседние улицы. */
private const val STATION_ZOOM = 16.0

/**
 * С этого зума приложение само спрашивает занятость у сетей. На экране тогда
 * один район, то есть человек выбирает, куда ехать, — здесь пять минут
 * отставания сервера уже важны. Раньше незачем: при виде на весь город
 * отдельные порты никто не разглядывает, а запросов ушло бы впятеро больше.
 */
private const val LIVE_ZOOM = 15.0

/** Через сколько метров пути занятость спрашивается заново. */
private const val LIVE_STEP_M = 300f

/** Зум в поездке: видно ближайшие повороты. */
private const val DRIVE_ZOOM = 18.0

/** От середины машины до полосы поездки под ней. */
private val CAR_MARGIN = 48.dp

/** Столько карту в поездке не трогают — и она возвращается к машине. */
private const val DRIVE_RETURN_MS = 15_000L

/** С этой ширины экран считается широким. */
private const val WIDE_DP = 600

/** Клетка в полкилометра: место округляется до неё для подписей заряда. */
private const val REACH_GRID = 200.0

/** Запрос доступа к месту уже показывали. */
private const val KEY_GEO_ASKED = "geo_asked"

/** Ждём, пока карта остановится: за один жест событий приходят сотни. */
private const val CAMERA_IDLE_MS = 700L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(viewModel: MainViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val stationsState by viewModel.stations.collectAsStateWithLifecycle()
    val prefs by viewModel.prefs.collectAsStateWithLifecycle()
    val selectedId by viewModel.selected.collectAsStateWithLifecycle()
    val userLocation by viewModel.userLocation.collectAsStateWithLifecycle()

    val drive by viewModel.drive.collectAsStateWithLifecycle()
    val driving = drive != null
    val car by viewModel.car.collectAsStateWithLifecycle()

    val mapView = rememberMapView()
    // Открытая панель переживает смену языка (recreate) и смерть процесса:
    // иначе человек возвращался бы в приложение к пустой карте.
    var panel by rememberSaveable { mutableStateOf(Panel.NONE) }
    var updateState by remember { mutableStateOf<UpdateState>(UpdateState.Idle) }

    // Автопроверка обновления при запуске: один запрос примерно на 5 КБ,
    // с троттлингом в 10 минут. Ошибки — сеть, лимит GitHub — глотаются молча
    // внутри launchUpdateCheck: человек не просил проверять.
    LaunchedEffect(Unit) {
        if (UpdateChecker.isAutoCheckEnabled(context)) {
            scope.launchUpdateCheck(context, force = false) { updateState = it }
        }
    }

    val visible = remember(stationsState.stations, prefs.filters) {
        viewModel.visible(stationsState, prefs.filters)
    }

    // Карточка станции открывается и по deep link — тогда выделение приходит
    // до того, как что-то нажали на карте. При холодном старте станций ещё
    // нет, поэтому эффект перезапускается, когда они появятся: иначе карточка
    // открылась бы позже, а карта так и осталась бы над Бишкеком.
    // Карта едет вместе с машиной, пока её не увели пальцем или не выбрали
    // станцию. Вернуться к машине — кнопка места.
    var follow by rememberSaveable { mutableStateOf(false) }

    val stationsReady = stationsState.stations.isNotEmpty()
    LaunchedEffect(selectedId, stationsReady) {
        val id = selectedId
        if (id != null) {
            panel = Panel.STATION
            follow = false
            val station = viewModel.station(id)
            if (station != null) {
                // Рядом есть другая станция — приближаем до распада группы,
                // иначе не понять, какая из них выбрана.
                val grouped = stationsState.stations.any {
                    it.id != id && distanceM(it, station) <= GROUP_DIAMETER_M
                }
                // aboveSheet считает, что север вверху; в поездке это не так.
                mapView.mapOrientation = 0f
                mapView.shiftCenter(0)
                val zoom = maxOf(mapView.zoomLevelDouble, if (grouped) SPLIT_ZOOM else STATION_ZOOM)
                mapView.controller.animateTo(aboveSheet(station.lat, station.lng, zoom, mapView.height), zoom, null)
            } else if (stationsState.origin == DataOrigin.NETWORK) {
                // Свежий список пришёл, а такой станции в нём нет — ссылка
                // устарела. Пустая панель без содержимого висела бы вечно.
                Toast.makeText(context, R.string.station_not_found, Toast.LENGTH_SHORT).show()
                viewModel.select(null)
            }
        } else if (panel == Panel.STATION) {
            panel = Panel.NONE
            if (viewModel.drive.value != null) follow = true
        }
    }

    // Полоса поездки закрывает низ карты: машина встаёт над ней, а там, где
    // полоса сбоку, — просто внизу.
    var barBounds by remember { mutableStateOf<Rect?>(null) }
    val carMargin = with(LocalDensity.current) { CAR_MARGIN.roundToPx() }
    fun carOffset(): Int {
        val height = mapView.height
        val bar = barBounds?.takeIf { mapView.width / 2f in it.left - carMargin..it.right + carMargin }
        return carOffset(height, bar?.top?.roundToInt() ?: height, carMargin)
    }

    // Поехали: карточка больше не нужна, карта встаёт на машину.
    fun followDrive() {
        val here = viewModel.userLocation.value ?: return
        mapView.shiftCenter(carOffset())
        mapView.controller.animateTo(GeoPoint(here.latitude, here.longitude), DRIVE_ZOOM, null)
        follow = true
    }
    LaunchedEffect(driving) {
        if (!driving) {
            barBounds = null
            return@LaunchedEffect
        }
        viewModel.select(null)
        // Где встать машине, видно, только когда полоса поездки уже на экране.
        snapshotFlow { barBounds }.filterNotNull().first()
        followDrive()
    }
    LaunchedEffect(Unit) {
        viewModel.arrived.collect {
            Toast.makeText(context, R.string.drive_arrived, Toast.LENGTH_LONG).show()
        }
    }

    // Одно определение места за раз: каждое нажатие добавляло бы ещё одного
    // слушателя GPS, а ответа можно ждать до пятнадцати секунд.
    var locating by remember { mutableStateOf<Job?>(null) }
    fun locate(silent: Boolean, move: Boolean = true) {
        if (locating != null) return
        locating = scope.launch {
            try {
                val location = getLocationOnce(context)
                if (location != null) {
                    viewModel.setUserLocation(location)
                    viewModel.sayHello(location)
                    if (move) {
                        val here = viewModel.userLocation.value ?: location
                        mapView.controller.animateTo(
                            GeoPoint(here.latitude, here.longitude), ME_ZOOM, null,
                        )
                        follow = true
                    }
                } else if (!silent) {
                    Toast.makeText(context, R.string.geo_unavailable, Toast.LENGTH_SHORT).show()
                }
            } finally {
                // Сброс — это и сигнал кнопке перестать крутиться: состояние
                // самой Job Compose не наблюдает.
                locating = null
            }
        }
    }

    // Отдельный файл настроек не попадает в резервную копию: на новом телефоне
    // доступа ещё нет, и спросить там нужно заново.
    val uiPrefs = remember { context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        // Пустой ответ — запрос прервали поворотом экрана, а не отказали.
        if (granted.isEmpty()) return@rememberLauncherForActivityResult
        uiPrefs.edit().putBoolean(KEY_GEO_ASKED, true).apply()
        if (granted.values.any { it }) {
            // Открытая по ссылке станция важнее: карта уже стоит на ней.
            locate(silent = false, move = viewModel.selected.value == null)
        } else {
            Toast.makeText(context, R.string.geo_denied, Toast.LENGTH_LONG).show()
        }
    }

    fun askPermission() = permissionLauncher.launch(
        arrayOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
    )

    val requestLocation: () -> Unit = {
        when {
            // В поездке место и так свежее — ждать спутники незачем.
            driving -> followDrive()
            hasLocationPermission(context) -> locate(silent = false)
            else -> askPermission()
        }
    }

    // Запуск: если доступ к месту уже есть, карта сразу встаёт над человеком.
    // Последнее известное место — мгновенно, свежая точка уточняет позже.
    // Раньше приложение открывало весь Бишкек и ждало нажатия кнопки.
    // Флаг сохраняется: поворот экрана и смена языка не должны снова
    // утаскивать карту, которую человек уже подвинул.
    var autoCentered by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (autoCentered) return@LaunchedEffect
        autoCentered = true
        val last = lastKnownLocation(context)
        viewModel.sayHello(last)
        if (!hasLocationPermission(context)) {
            // Сами спрашиваем один раз: отказавшемуся вопрос при каждом запуске
            // только мешал бы. Передумает — кнопка места спросит снова.
            if (!uiPrefs.getBoolean(KEY_GEO_ASKED, false)) askPermission()
            return@LaunchedEffect
        }
        // Deep link на станцию важнее: карта уже едет к ней.
        val followMe = viewModel.selected.value == null
        last?.let {
            viewModel.setUserLocation(it)
            if (followMe) {
                mapView.controller.setZoom(ME_ZOOM)
                mapView.controller.setCenter(GeoPoint(it.latitude, it.longitude))
                follow = true
            }
        }
        locate(silent = true, move = followMe)
    }

    // Счётчик движений карты. Не состояние Compose: иначе весь экран
    // пересобирался бы на каждом кадре прокрутки.
    val camera = remember { MutableStateFlow(0) }
    val onScreen by rememberUpdatedState(visible)
    val lifecycleOwner = LocalLifecycleOwner.current

    // Место обновляется, только пока приложение на экране. Окно с запросом
    // доступа тоже ставит его на паузу, поэтому после «Разрешить» блок
    // запускается заново уже с доступом.
    LaunchedEffect(Unit) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!hasLocationPermission(context)) return@repeatOnLifecycle
            var asked: Location? = null
            locationUpdates(context).collect { location ->
                viewModel.setUserLocation(location)
                // В дороге на экран въезжают новые станции — спросить и их.
                if (follow && (asked?.distanceTo(location) ?: Float.MAX_VALUE) > LIVE_STEP_M) {
                    asked = location
                    camera.value++
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.resume() }
    }

    LaunchedEffect(stationsReady) {
        if (!stationsReady) return@LaunchedEffect
        // Вернулись в приложение — подписка начинается заново и спрашивает
        // сети ещё раз; в фоне не делается ничего.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            camera.collectLatest {
                delay(CAMERA_IDLE_MS)
                if (mapView.zoomLevelDouble < LIVE_ZOOM) return@collectLatest
                val box = mapView.boundingBox
                viewModel.refreshLive(
                    onScreen.filter { box.contains(it.lat, it.lng) }.mapNotNullTo(HashSet()) { it.network }
                )
            }
        }
    }

    // В поездке руки заняты: карта, которую сдвинули, возвращается сама.
    LaunchedEffect(driving, follow, panel) {
        if (!driving || follow || panel != Panel.NONE) return@LaunchedEffect
        camera.collectLatest {
            delay(DRIVE_RETURN_MS)
            followDrive()
        }
    }

    LaunchedEffect(Unit) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.watchCar() }
    }

    // Метки пересчитываются на каждый процент заряда и полкилометра пути, а не
    // на каждую точку GPS: глазом разницы нет, а меток шесть сотен.
    val battery = car.battery
    val hereLat = userLocation?.let { (it.latitude * REACH_GRID).roundToInt() / REACH_GRID }
    val hereLng = userLocation?.let { (it.longitude * REACH_GRID).roundToInt() / REACH_GRID }
    val arrivalAt = remember(
        battery?.percent?.roundToInt(), battery?.capacityKwh?.roundToInt(), battery?.per100?.roundToInt(),
        hereLat, hereLng,
    ) {
        if (battery == null || hereLat == null || hereLng == null) null
        else { to: LatLng -> battery.arrivalAt(to, LatLng(hereLat, hereLng)) }
    }

    val insets = WindowInsets.safeDrawing.asPaddingValues()

    Box(Modifier.fillMaxSize()) {
        StationMap(
            mapView = mapView,
            stations = visible,
            selectedId = selectedId,
            onSelect = viewModel::select,
            onCamera = { camera.value++ },
            me = userLocation,
            follow = follow,
            driving = driving,
            carOffset = carOffset(),
            route = drive?.route,
            arrivalAt = arrivalAt,
            onLeave = {
                follow = false
                viewModel.mapTouched()
            },
            modifier = Modifier.fillMaxSize(),
        )

        Column(
            Modifier
                .align(Alignment.TopCenter)
                .padding(insets)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .fillMaxWidth(),
        ) {
            // Частое — слева под большим пальцем при чтении карты; редкое —
            // справа. Определение места уехало вниз, к пальцу.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                MapButton(
                    AppIcons.Filter,
                    R.string.btn_filters,
                    // Без отметки человек забывал о включённом фильтре и
                    // думал, что станции пропали.
                    dot = !prefs.filters.isDefault,
                ) { panel = Panel.FILTERS }
                Spacer(Modifier.size(8.dp))
                MapButton(AppIcons.List, R.string.btn_list) {
                    panel = Panel.NEAREST
                    val anchor = userLocation?.let { Anchor(it.latitude, it.longitude, true) }
                        ?: (mapView.mapCenter as GeoPoint).let { Anchor(it.latitude, it.longitude, false) }
                    viewModel.loadNearest(anchor)
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    ChargePill(car, onClick = { panel = Panel.CAR })
                }
                MapButton(AppIcons.Refresh, R.string.btn_refresh) {
                    viewModel.refresh()
                    camera.value++
                }
                Spacer(Modifier.size(8.dp))
                MapButton(AppIcons.Settings, R.string.settings_title) { panel = Panel.SETTINGS }
            }
            Spacer(Modifier.size(8.dp))
            Banner(stationsState)
        }

        if (stationsState.loading && stationsState.stations.isEmpty()) {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }

        val locateButton = @Composable {
            FloatingActionButton(
                onClick = requestLocation,
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.primary,
            ) {
                // Пока ждём спутники, кнопка крутится: иначе полминуты тишины
                // выглядели бы как неработающая кнопка.
                if (locating != null) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                } else {
                    Icon(AppIcons.MyLocation, contentDescription = stringResource(R.string.btn_locate))
                }
            }
        }
        val driveBar = @Composable { modifier: Modifier ->
            drive?.let { DriveBar(it, battery, onStop = viewModel::stopDrive, modifier.onGloballyPositioned { at -> barBounds = at.boundsInRoot() }) }
        }
        val bottom = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .padding(insets)
            .padding(16.dp)
        // На широком экране — в машине и на телефоне боком — полоса поездки
        // занимает угол, а не весь низ: дорогу впереди должно быть видно.
        if (LocalConfiguration.current.screenWidthDp >= WIDE_DP) {
            Row(bottom, Arrangement.SpaceBetween, Alignment.Bottom) {
                Box(Modifier.weight(1f)) { driveBar(Modifier.widthIn(max = 440.dp)) }
                locateButton()
            }
        } else {
            Column(bottom, Arrangement.spacedBy(12.dp), Alignment.End) {
                locateButton()
                driveBar(Modifier)
            }
        }
    }

    when (panel) {
        Panel.STATION -> selectedId?.let { id ->
            viewModel.station(id)?.let { station ->
                StationSheet(
                    station = station,
                    nav = prefs.nav,
                    arrival = battery?.arrivalAt(station, userLocation),
                    onDismiss = { viewModel.select(null) },
                )
            }
        }

        Panel.NEAREST -> NearestSheet(
            viewModel = viewModel,
            fromUser = userLocation != null,
            arrivalAt = { if (userLocation == null) null else battery?.arrivalAt(it, userLocation) },
            onSelect = { id ->
                panel = Panel.NONE
                viewModel.select(id)
            },
            onDismiss = { panel = Panel.NONE },
        )

        Panel.FILTERS -> FiltersSheet(
            filters = prefs.filters,
            matchCount = visible.size,
            onFilters = viewModel::setFilters,
            onDismiss = { panel = Panel.NONE },
        )

        Panel.SETTINGS -> SettingsSheet(
            viewModel = viewModel,
            prefs = prefs,
            onAbout = { panel = Panel.ABOUT },
            onDismiss = { panel = Panel.NONE },
        )

        Panel.ABOUT -> AboutSheet(onDismiss = { panel = Panel.NONE })

        Panel.CAR -> CarSheet(
            car = car,
            onManual = viewModel::setCharge,
            onConnect = { viewModel.connectCar() },
            onForget = {
                viewModel.forgetCar()
                panel = Panel.NONE
            },
            onDismiss = { panel = Panel.NONE },
        )

        Panel.NONE -> Unit
    }

    UpdateDialog(
        state = updateState,
        onState = { updateState = it },
        checker = context.container.updateChecker,
    )
}

/**
 * Центр карты, при котором станция окажется в верхней четверти экрана.
 * Карточка закрывает нижнюю половину, и при обычном центрировании выбранная
 * метка пряталась ровно под ней.
 */
private fun aboveSheet(lat: Double, lng: Double, zoom: Double, mapHeightPx: Int): GeoPoint {
    if (mapHeightPx <= 0) return GeoPoint(lat, lng)
    val shiftPx = mapHeightPx * 0.25
    // Градусов долготы на пиксель на экваторе; по широте в Меркаторе
    // множитель cos(lat).
    val degPerPx = 360.0 / (TileSystem.getTileSize() * Math.pow(2.0, zoom))
    val dLat = shiftPx * degPerPx * Math.cos(Math.toRadians(lat))
    return GeoPoint(lat - dLat, lng)
}

@Composable
private fun MapButton(
    icon: ImageVector,
    labelRes: Int,
    dot: Boolean = false,
    onClick: () -> Unit,
) {
    Box {
        FilledIconButton(
            onClick = onClick,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) {
            Icon(icon, contentDescription = stringResource(labelRes))
        }
        if (dot) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(10.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
            )
        }
    }
}

/**
 * Полоса состояния данных: нет связи или сервер ответил ошибкой. Про станции
 * без свежей занятости здесь не говорится — их видно по серым меткам.
 */
@Composable
private fun Banner(state: com.chargekg.app.data.StationsState) {
    val error = state.error
    val hasData = state.stations.isNotEmpty()
    val text = when {
        // Сырой текст исключения OkHttp приходит по-английски: при выбранном
        // русском он выглядел бы в интерфейсе чужим мусором.
        error is LoadError.Offline && hasData -> stringResource(R.string.banner_offline)
        error is LoadError.Offline -> stringResource(R.string.banner_no_connection)

        error is LoadError.Message && hasData ->
            stringResource(R.string.banner_error_cached, error.text)

        error is LoadError.Message -> stringResource(R.string.banner_error, error.text)

        else -> null
    } ?: return

    // Закрытие привязано к тексту и переживает перезапуск: одна и та же
    // ошибка не должна кричать при каждом открытии. Новая
    // беда — другой текст — покажется снова.
    val context = LocalContext.current
    val store = remember { context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE) }
    var dismissed by remember { mutableStateOf(store.getString("banner_dismissed", null)) }
    if (dismissed == text) return

    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text,
                Modifier
                    .weight(1f)
                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
            )
            IconButton(
                onClick = {
                    dismissed = text
                    store.edit().putString("banner_dismissed", text).apply()
                },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    AppIcons.Close,
                    contentDescription = stringResource(R.string.btn_close),
                    Modifier.size(18.dp),
                )
            }
        }
    }
}
