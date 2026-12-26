package com.chargekg.app.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.location.Location
import android.preference.PreferenceManager
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.chargekg.app.BuildConfig
import com.chargekg.app.R
import com.chargekg.app.data.Station
import com.chargekg.app.domain.Cluster
import com.chargekg.app.domain.Arrival
import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.Reach
import com.chargekg.app.domain.Route
import com.chargekg.app.domain.SPLIT_ZOOM
import com.chargekg.app.domain.groupNearby
import com.chargekg.app.domain.separate
import com.chargekg.app.domain.turn
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import kotlin.math.abs
import kotlin.math.hypot

/** Бишкек — стартовый вид карты, как и на сайте. */
val BISHKEK = GeoPoint(42.8746, 74.6122)

const val START_ZOOM = 12.0

/**
 * Настройка osmdroid. Кэш тайлов ограничен потолком: это единственное, что
 * приложение заметно пишет на диск, и без ограничения он рос бы бесконечно.
 */
fun configureOsmdroid(context: Context) {
    val config = Configuration.getInstance()
    @Suppress("DEPRECATION")
    config.load(context, PreferenceManager.getDefaultSharedPreferences(context))
    // Публичные тайлы OSM отдают 429 без внятного User-Agent.
    config.userAgentValue = "${BuildConfig.APPLICATION_ID}/${BuildConfig.VERSION_NAME}"
    config.osmdroidBasePath = context.filesDir
    config.osmdroidTileCache = context.cacheDir.resolve("tiles")
    config.tileFileSystemCacheMaxBytes = 40L * 1024 * 1024
    config.tileFileSystemCacheTrimBytes = 32L * 1024 * 1024
}

/**
 * MapView живёт вне рекомпозиции и получает события жизненного цикла: без
 * onPause() osmdroid продолжает грузить тайлы свёрнутым, тратя чужой трафик.
 */
@Composable
fun rememberMapView(): MapView {
    val context = LocalContext.current
    fun create(center: GeoPoint, zoom: Double) = MapView(context).apply {
        setTileSource(TileSourceFactory.MAPNIK)
        setMultiTouchControls(true)
        // Тайлы кончаются раньше, но станции на одной площадке иногда стоят в
        // двадцати метрах: ещё два уровня дают развести и их метки.
        maxZoomLevel = 21.0
        // Кнопки зума не нужны: жесты есть у всех, а панель перекрывает карту.
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        controller.setZoom(zoom)
        controller.setCenter(center)
    }
    // Сохраняется только камера — центр и зум, читаются в момент сохранения.
    // Смена языка пересоздаёт активность, и без этого карта каждый раз
    // возвращалась бы к Бишкеку, как и после смерти процесса.
    val mapView = rememberSaveable(
        saver = Saver<MapView, List<Double>>(
            save = { listOf(it.mapCenter.latitude, it.mapCenter.longitude, it.zoomLevelDouble) },
            restore = { create(GeoPoint(it[0], it[1]), it[2]) },
        )
    ) { create(BISHKEK, START_ZOOM) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onDetach()
        }
    }
    return mapView
}

/** В поездке машина стоит на этой доле высоты экрана: видеть надо дорогу впереди. */
private const val CAR_AT = 0.75

/**
 * На сколько пикселей ниже середины экрана высотой [height] держать машину.
 * [floor] — верх того, что закрывает низ карты, [margin] — отступ от него.
 */
fun carOffset(height: Int, floor: Int, margin: Int): Int =
    (minOf((height * CAR_AT).toInt(), floor - margin) - height / 2).coerceAtLeast(0)

/**
 * Перенести опорную точку карты на [offsetY] пикселей ниже середины экрана.
 * Картинка при этом не сдвигается: прыжок посреди дороги сбивал бы с толку.
 */
fun MapView.shiftCenter(offsetY: Int) {
    if (mapCenterOffsetY == offsetY) return
    val pivot = projection.unrotateAndScalePoint(width / 2, height / 2 + offsetY, null)
    val at = projection.fromPixels(pivot.x, pivot.y)
    setMapCenterOffset(0, offsetY)
    if (height > 0) controller.setCenter(at)
}

/** Дальше этого между двумя точками машина не едет, а сразу встаёт на место. */
private const val JUMP_M = 500.0

/** Станцию, до которой не доехать, видно, но выбирать её не тянет. */
private const val UNREACHABLE_ALPHA = 0.35f

/** Дорога съест хотя бы столько процентов — остаток стоит подписать. */
private const val LABEL_NEED_PERCENT = 5.0

/** Чуть меньше секунды между точками: к следующей машина уже доехала. */
private const val MOVE_MS = 950L

/**
 * «Я» на карте: машина, вид сверху, носом по ходу движения. Рисуется прямо на
 * канве, без битмапов и маркеров: ей не нужны клики, а зачистка меток по типу
 * Marker её не заденет.
 */
private class MeOverlay(
    private val density: Float,
    private val map: MapView,
    private val line: RouteOverlay,
) : Overlay() {
    /** Карта едет вместе с машиной. */
    var follow = false
        set(value) {
            field = value
            if (value) keepCentered()
        }

    /** В поездке карта повёрнута так, что дорога впереди — вверху экрана. */
    var headingUp = false

    /** Пока палец на экране, карту двигает только человек. */
    var touching = false

    private var point: GeoPoint? = null
    private var bearing = 0f
    private var animator: ValueAnimator? = null

    private val px = android.graphics.Point()
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x332F6FED }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2F6FED.toInt() }
    private val glass = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF14284F.toInt() }
    private val lamp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFE27A.toInt() }
    private val stop = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE5383B.toInt() }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        setShadowLayer(3f * density, 0f, density, 0x80000000.toInt())
    }

    // Стёкла сужаются к крыше — без этого сверху виден просто прямоугольник.
    // Размеры в dp, центр машины в нуле, нос вверх.
    private val windshield = quad(-6.5f, -8f, 6.5f, -8f, 5f, -2.5f, -5f, -2.5f)
    private val rearWindow = quad(-5f, 8f, 5f, 8f, 6f, 12f, -6f, 12f)

    fun moveTo(target: GeoPoint, targetBearing: Float) {
        animator?.cancel()
        val from = point
        if (from == null || from.distanceToAsDouble(target) > JUMP_M) {
            place(target, targetBearing)
            return
        }
        val startBearing = bearing
        val delta = turn(startBearing, targetBearing)
        // Стоим — перерисовывать карту шестьдесят раз в секунду незачем.
        if (from.distanceToAsDouble(target) < 1.0 && abs(delta) < 1f) {
            place(target, targetBearing)
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MOVE_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                place(
                    GeoPoint(
                        from.latitude + (target.latitude - from.latitude) * t,
                        from.longitude + (target.longitude - from.longitude) * t,
                    ),
                    startBearing + delta * t,
                )
            }
            start()
        }
    }

    fun stop() {
        animator?.cancel()
    }

    private fun place(at: GeoPoint, heading: Float) {
        point = at
        line.car = LatLng(at.latitude, at.longitude)
        bearing = (heading + 360f) % 360f
        keepCentered()
        map.invalidate()
    }

    private fun keepCentered() {
        // Карта уже летит к человеку по кнопке — не перебиваем её на полпути.
        if (!follow || touching || map.isAnimating) return
        if (headingUp) map.setMapOrientation(-bearing, false)
        point?.let { map.controller.setCenter(it) }
    }

    override fun draw(c: Canvas, osmv: MapView, shadow: Boolean) {
        if (shadow) return
        val g = point ?: return
        osmv.projection.toPixels(g, px)
        c.save()
        c.translate(px.x.toFloat(), px.y.toFloat())
        c.scale(density, density)
        c.drawCircle(0f, 0f, 26f, halo)
        c.rotate(bearing)
        c.drawRoundRect(-10.5f, -19.5f, 10.5f, 19.5f, 7.5f, 7.5f, outline)
        c.drawRoundRect(-8.5f, -17.5f, 8.5f, 17.5f, 5.5f, 5.5f, body)
        c.drawPath(windshield, glass)
        c.drawPath(rearWindow, glass)
        c.drawRoundRect(-7f, -17f, -3.5f, -14.5f, 1f, 1f, lamp)
        c.drawRoundRect(3.5f, -17f, 7f, -14.5f, 1f, 1f, lamp)
        c.drawRoundRect(-7f, 15f, -3.5f, 17f, 1f, 1f, stop)
        c.drawRoundRect(3.5f, 15f, 7f, 17f, 1f, 1f, stop)
        c.restore()
    }

    private fun quad(vararg p: Float) = Path().apply {
        moveTo(p[0], p[1])
        lineTo(p[2], p[3])
        lineTo(p[4], p[5])
        lineTo(p[6], p[7])
        close()
    }
}

@Composable
fun StationMap(
    mapView: MapView,
    stations: List<Station>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onCamera: () -> Unit,
    me: Location?,
    follow: Boolean,
    driving: Boolean,
    /** На сколько пикселей ниже середины экрана машина в поездке. */
    carOffset: Int,
    route: Route?,
    /** Сколько заряда останется в этом месте; null — заряд или место неизвестны. */
    arrivalAt: ((LatLng) -> Arrival)?,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = LocalContext.current.resources
    val line = remember(mapView) { RouteOverlay(resources.displayMetrics.density) }
    val reach = remember(mapView) { ReachOverlay(resources.displayMetrics.density) }
    val meOverlay = remember(mapView) { MeOverlay(resources.displayMetrics.density, mapView, line) }
    LaunchedEffect(me) {
        if (me == null) return@LaunchedEffect
        if (meOverlay !in mapView.overlays) mapView.overlays.add(meOverlay)
        meOverlay.moveTo(GeoPoint(me.latitude, me.longitude), me.bearing)
    }
    LaunchedEffect(follow) { meOverlay.follow = follow }
    LaunchedEffect(driving) {
        meOverlay.headingUp = driving
        if (!driving) mapView.mapOrientation = 0f
    }
    LaunchedEffect(driving, follow, carOffset) {
        if (!driving) mapView.shiftCenter(0) else if (follow) mapView.shiftCenter(carOffset)
    }
    DisposableEffect(driving) {
        // Навигатор с погасшим экраном бесполезен, а GPS без экрана мы не держим.
        mapView.keepScreenOn = driving
        onDispose { mapView.keepScreenOn = false }
    }
    DisposableEffect(mapView) {
        // В самый низ: метки станций и машина должны остаться поверх линии.
        mapView.overlays.add(0, line)
        onDispose { mapView.overlays.removeAll(listOf(line, reach)) }
    }
    LaunchedEffect(route) {
        line.route = route
        mapView.invalidate()
    }
    val leave by rememberUpdatedState(onLeave)
    DisposableEffect(mapView) {
        watchDrag(mapView, onTouch = { meOverlay.touching = it }, onDrag = { leave() })
        onDispose {
            mapView.setOnTouchListener(null)
            meOverlay.stop()
            mapView.overlays.remove(meOverlay)
        }
    }
    var zoom by remember { mutableDoubleStateOf(mapView.zoomLevelDouble) }

    DisposableEffect(mapView) {
        val listener = object : MapListener {
            override fun onZoom(event: ZoomEvent?): Boolean {
                zoom = event?.zoomLevel ?: mapView.zoomLevelDouble
                onCamera()
                return false
            }

            override fun onScroll(event: ScrollEvent?): Boolean {
                // Карту везёт сама машина — это не жест. Иначе паузы «карта
                // остановилась» в дороге не наступило бы никогда.
                if (!meOverlay.follow || meOverlay.touching) onCamera()
                return false
            }
        }
        mapView.addMapListener(listener)
        onDispose { mapView.removeMapListener(listener) }
    }

    // onZoom приходит на каждом кадре щипка. Метки зависят только от того,
    // по какую сторону порога зум, — его и наблюдаем, а не само число.
    val split by remember { derivedStateOf { zoom >= SPLIT_ZOOM } }
    val clusters = remember(stations, split) {
        if (split) separate(stations) else groupNearby(stations)
    }

    // Метки переиспользуются по идентификатору группы: новый Marker заводится
    // только для появившейся группы. Смена выделения поэтому стоит двух
    // иконок из кэша, а не шестисот новых объектов.
    val markers = remember(mapView) { HashMap<String, Marker>() }
    LaunchedEffect(clusters, selectedId, arrivalAt) {
        // MapView живёт дольше этой функции. Если карта вернулась в
        // композицию, на ней остались метки прежнего прохода, о которых
        // свежая таблица не знает, — без чистки они задвоились бы.
        if (markers.isEmpty()) mapView.overlays.removeAll { it is Marker }
        val alive = HashSet<String>(clusters.size * 2)
        val far = ArrayList<Pair<Double, ReachLabel>>()
        for (cluster in clusters) {
            alive += cluster.id
            val marker = markers.getOrPut(cluster.id) {
                Marker(mapView).apply {
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    // Попап osmdroid не используется: карточка станции живёт в
                    // Compose и умеет тему и выбранный язык.
                    infoWindow = null
                    mapView.overlays.add(this)
                }
            }
            bind(marker, mapView, cluster, cluster.id == selectedId, onSelect) { leave() }
            val arrival = arrivalAt?.invoke(LatLng(cluster.lat, cluster.lng))
            marker.alpha = if (arrival?.reach == Reach.NO) UNREACHABLE_ALPHA else 1f
            // В городе заряд у всех станций один и тот же — подписи только
            // шумели бы. Они нужны там, где дорога его заметно съест.
            if (arrival != null && arrival.reach != Reach.NO &&
                (arrival.needPercent >= LABEL_NEED_PERCENT || arrival.reach != Reach.OK)
            ) {
                val text = resources.getString(R.string.reach_label, arrival.percent)
                far += arrival.needPercent to ReachLabel(marker.position, text, arrival.reach)
            }
        }
        val gone = markers.keys.filter { it !in alive }
        for (id in gone) {
            markers.remove(id)?.let { mapView.overlays.remove(it) }
        }
        reach.labels = far.sortedBy { it.first }.map { it.second }
        reach.pins = clusters.map { GeoPoint(it.lat, it.lng) }
        // Новые метки добавляются в конец и легли бы поверх подписей и машины.
        mapView.overlays.remove(reach)
        mapView.overlays.add(reach)
        if (mapView.overlays.remove(meOverlay)) mapView.overlays.add(meOverlay)
        mapView.invalidate()
    }

    AndroidView(modifier = modifier, factory = { mapView })
}

/**
 * Отличить «увёл карту пальцем» от щипка и нажатия: только первое значит, что
 * человек смотрит другое место и возвращать его к машине нельзя.
 */
@SuppressLint("ClickableViewAccessibility") // Нажатия обрабатывает сама карта.
private fun watchDrag(mapView: MapView, onTouch: (Boolean) -> Unit, onDrag: () -> Unit) {
    val slop = ViewConfiguration.get(mapView.context).scaledTouchSlop
    var x = 0f
    var y = 0f
    var pinch = false
    mapView.setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x = event.x
                y = event.y
                pinch = false
                onTouch(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> pinch = true
            MotionEvent.ACTION_MOVE ->
                if (!pinch && hypot(event.x - x, event.y - y) > slop) onDrag()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onTouch(false)
        }
        false
    }
}

private fun bind(
    marker: Marker,
    mapView: MapView,
    cluster: Cluster,
    selected: Boolean,
    onSelect: (String) -> Unit,
    onLeave: () -> Unit,
) {
    val lat = cluster.lat
    val lng = cluster.lng
    if (marker.position.latitude != lat || marker.position.longitude != lng) {
        marker.position = GeoPoint(lat, lng)
    }
    // Иконка берётся из кэша PinIcons: присвоить готовый объект дёшево,
    // дорого было рисовать новый битмап.
    marker.icon = PinIcons.forCluster(mapView.resources, cluster, selected)
    val single = cluster.single
    marker.setOnMarkerClickListener { _, _ ->
        if (single != null) {
            onSelect(single.id)
        } else {
            // По группе открывать нечего — приближаем сразу туда, где она
            // распадётся на отдельные станции.
            onLeave()
            mapView.controller.animateTo(GeoPoint(lat, lng), SPLIT_ZOOM, null)
        }
        true
    }
}
