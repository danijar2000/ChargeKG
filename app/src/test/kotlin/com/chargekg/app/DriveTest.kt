package com.chargekg.app

import android.location.Location
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.chargekg.app.data.Network
import com.chargekg.app.data.PortState
import com.chargekg.app.domain.Filters
import com.chargekg.app.pb.NearestList
import com.chargekg.app.pb.NearestStation
import com.chargekg.app.pb.Route
import com.chargekg.app.pb.Station
import com.chargekg.app.ui.MainViewModel
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

/** Поездка целиком: станция из Fixtures стоит в 42.8, 74.6, едем к ней с юга. */
@RunWith(RobolectricTestRunner::class)
class DriveTest {
    private lateinit var server: MockWebServer
    private lateinit var vm: MainViewModel
    private val asked = AtomicInteger()

    @Volatile
    private var routeCode = 200

    /** Линия маршрута; пустая — прямая от машины к станции. */
    @Volatile
    private var line = ""
    private val routeAsked = java.util.concurrent.CopyOnWriteArrayList<String?>()

    /** Ответ /v2/nearest; null — сервер его не дал. */
    @Volatile
    private var nearest: List<Station>? = null
    private val nearestAsked = java.util.concurrent.CopyOnWriteArrayList<String?>()
    private var seconds = 1_000L
    private var lat = 42.78

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.startsWith("/v2/stations") -> proto(pbStations(pbStation()))
                request.path!!.startsWith("/v2/route") -> {
                    asked.incrementAndGet()
                    if (routeCode != 200) MockResponse().setResponseCode(routeCode)
                    else {
                        routeAsked += request.requestUrl!!.queryParameter("bearing")
                        proto(Route.newBuilder().setRoadM(2400).setRoadS(240).setPolyline(line).build())
                    }
                }
                request.path!!.startsWith("/v2/nearest") -> {
                    nearestAsked += request.requestUrl!!.queryParameter("bearing")
                    nearest?.let { list ->
                        proto(
                            NearestList.newBuilder().setRouted(true)
                                .addAllStations(list.map { NearestStation.newBuilder().setStation(it).build() })
                                .build()
                        )
                    } ?: MockResponse().setResponseCode(503)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val app = ApplicationProvider.getApplicationContext<ChargeKgApp>()
        app.container = AppContainer(app, server.url("/").toString())
        vm = MainViewModel(app, SavedStateHandle())
        waitFor { vm.station(ID) != null }
    }

    @After
    fun tearDown() = server.shutdown()

    private fun waitFor(done: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000
        while (!done()) {
            check(System.nanoTime() < until) { "не дождались" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    /** Секунды езды на север со скоростью [speed] м/с. */
    private fun ride(count: Int, speed: Float = 10f, lng: Double = 74.6) = repeat(count) {
        seconds++
        lat += speed / 111_320.0
        vm.setUserLocation(Location("gps").apply {
            latitude = lat
            longitude = lng
            accuracy = 5f
            this.speed = speed
            elapsedRealtimeNanos = seconds * 1_000_000_000
        })
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `выбрали станцию, закрыли карточку и поехали — маршрут строится сам`() {
        ride(1, speed = 0f)
        vm.select(ID)
        vm.select(null)
        ride(4)
        assertNull(vm.drive.value)
        ride(6)
        assertEquals(ID, vm.drive.value?.station?.id)
        waitFor { vm.drive.value?.route != null }

        val before = vm.drive.value!!.leftM
        ride(20)
        assertTrue(vm.drive.value!!.leftM < before)
        assertEquals(1, asked.get())

        // Двадцать метров до станции — приехали, хотя машина ещё едет.
        while (lat < 42.7997) ride(1)
        assertNotNull(vm.drive.value)
        ride(3)
        assertNull(vm.drive.value)

        // Проехали мимо — ведёт обратно к той же станции.
        ride(8)
        assertEquals(ID, vm.drive.value?.station?.id)
    }

    @Test
    fun `съехали с маршрута — дорога строится заново`() {
        ride(1, speed = 0f)
        vm.select(ID)
        ride(25)
        waitFor { vm.drive.value?.route != null }
        ride(15, lng = 74.605)
        waitFor { asked.get() == 2 }
    }

    @Test
    fun `встали на светофоре — маршрут всё равно строится по ходу`() {
        ride(25)
        ride(3, speed = 0f)
        vm.select(ID)
        waitFor { vm.drive.value?.route != null }
        assertEquals(listOf<String?>("0"), routeAsked.toList())
    }

    @Test
    fun `маршрут ведёт назад — строим заново, а не ждём разворота`() {
        // Линия с севера на юг, а мы по той же улице едем на север.
        line = encode(listOf(42.79 to 74.6, 42.785 to 74.6, 42.78 to 74.6, 42.775 to 74.6))
        ride(1, speed = 0f)
        vm.select(ID)
        ride(10)
        waitFor { vm.drive.value?.route != null }
        line = ""
        ride(12)
        waitFor { asked.get() == 2 }
        ride(12)
        assertEquals(2, asked.get())
    }

    private fun encode(points: List<Pair<Double, Double>>): String {
        val out = StringBuilder()
        var last = 0L to 0L
        fun put(delta: Long) {
            var v = if (delta < 0) (delta shl 1).inv() else delta shl 1
            while (v >= 0x20) {
                out.append(((v and 0x1f or 0x20) + 63).toInt().toChar())
                v = v shr 5
            }
            out.append((v + 63).toInt().toChar())
        }
        for ((a, b) in points) {
            val now = Math.round(a * 1e5) to Math.round(b * 1e5)
            put(now.first - last.first)
            put(now.second - last.second)
            last = now
        }
        return out.toString()
    }

    @Test
    fun `без станции едем просто так, а выбранная в пути становится целью`() {
        ride(25)
        assertNotNull(vm.drive.value)
        assertNull(vm.drive.value?.station)
        vm.select(ID)
        assertEquals(ID, vm.drive.value?.station?.id)
        waitFor { vm.drive.value?.route != null }
    }

    @Test
    fun `сервер не дал маршрут — поездка идёт, спрашиваем не чаще раза в десять секунд`() {
        routeCode = 503
        ride(1, speed = 0f)
        vm.select(ID)
        // Недолго: через десять секунд после отказа приложение спросит снова.
        ride(9)
        waitFor { asked.get() == 1 }
        ride(5)
        assertNull(vm.drive.value?.route)
        assertTrue(vm.drive.value!!.leftM > 0)
        assertEquals(1, asked.get())
    }

    @Test
    fun `завершили сами — поездка не возвращается, пока не выбрали станцию`() {
        ride(25)
        vm.stopDrive()
        ride(60)
        assertNull(vm.drive.value)
        vm.select(ID)
        ride(25)
        assertEquals(ID, vm.drive.value?.station?.id)
    }

    @Test
    fun `станция, у которой стоим, целью не становится`() {
        lat = 42.8
        ride(1, speed = 0f)
        vm.select(ID)
        vm.select(null)
        ride(25)
        assertNotNull(vm.drive.value)
        assertNull(vm.drive.value?.station)
    }

    @Test
    fun `станцию не выбирали — едем к ближайшей по ходу, минуя занятую`() {
        val busy = pbStation(id = "spark:2", free = 0).toBuilder().setLng(74.59).build()
        nearest = listOf(busy, pbStation())
        ride(10)
        waitFor { vm.drive.value?.route != null }
        assertEquals(ID, vm.drive.value?.station?.id)
        assertTrue(vm.drive.value!!.auto)
        // Едем на север — это курс 0.
        assertEquals(listOf<String?>("0"), nearestAsked.toList())

        // Свернули — станция ищется заново.
        ride(15, lng = 74.605)
        waitFor { nearestAsked.size == 2 }

        // Нажали на неё сами — больше не меняем.
        vm.select(ID)
        assertEquals(false, vm.drive.value?.auto)
    }

    @Test
    fun `до ближней по списку не хватит заряда — ведём к той, до которой хватит`() {
        val far = pbStation(id = "spark:2").toBuilder().setLat(42.88).build()
        nearest = listOf(far, pbStation())
        vm.setCharge(percent = 5.0, capacityKwh = 60.0, per100 = 18.0)
        ride(12)
        waitFor { vm.drive.value?.station != null }
        assertEquals(ID, vm.drive.value?.station?.id)
        // Заряд, указанный вручную, в дороге убывает.
        assertTrue(vm.car.value.percent!! < 5.0)
    }

    @Test
    fun `фильтр сменили в дороге — станция подбирается под него сразу`() {
        nearest = listOf(pbStation())
        ride(10)
        waitFor { vm.drive.value?.station?.id == ID }
        nearest = listOf(pbStation(), pbStation(id = "evion:2").toBuilder().setLng(74.61).build())
        vm.setFilters(Filters(networksOff = setOf("spark")))
        assertNull(vm.drive.value?.station)
        waitFor { vm.drive.value?.station?.id == "evion:2" }

        // Выбранную человеком фильтр не отменяет.
        vm.select(ID)
        vm.setFilters(Filters(networksOff = setOf("spark", "evion")))
        assertEquals(ID, vm.drive.value?.station?.id)
    }

    @Test
    fun `порты заняли в пути — найденную станцию меняем, а выбранную нет`() {
        val other = pbStation(id = "spark:2").toBuilder().setLng(74.61).build()
        nearest = listOf(pbStation())
        ride(10)
        waitFor { vm.drive.value?.station?.id == ID }
        assertEquals(2, vm.drive.value?.station?.free)

        nearest = listOf(pbStation(free = 0, busy = 3), other)
        occupy(PortState.BUSY)
        waitFor { vm.drive.value?.station?.id == "spark:2" }

        // Выбрали занятую сами: едем к ней и видим, что мест нет.
        vm.select(ID)
        assertEquals(0, vm.drive.value?.station?.free)
        occupy(PortState.OFFLINE)
        waitFor { vm.drive.value?.station?.offline == 1 }
        assertEquals(ID, vm.drive.value?.station?.id)
    }

    private fun occupy(state: PortState) =
        ApplicationProvider.getApplicationContext<ChargeKgApp>().container.repository
            .applyLive(Network.SPARK, mapOf("$ID#1" to state))

    @Test
    fun `проехали мимо найденной станции — ищем следующую`() {
        nearest = listOf(pbStation())
        lat = 42.796
        ride(10)
        waitFor { vm.drive.value?.station?.id == ID }
        while (lat < 42.8) ride(1)
        assertNull(vm.drive.value)

        nearest = listOf(pbStation(), pbStation(id = "spark:2").toBuilder().setLat(42.82).build())
        ride(8)
        waitFor { vm.drive.value?.station?.id == "spark:2" }
    }

    @Test
    fun `встали в сорока метрах от станции — тоже приехали`() {
        nearest = listOf(pbStation())
        lat = 42.796
        ride(10)
        waitFor { vm.drive.value?.station?.id == ID }
        while (lat < 42.79964) ride(1)
        assertNotNull(vm.drive.value)
        ride(6, speed = 0f)
        assertNull(vm.drive.value)

        // Зарядились и уехали — это новая поездка, а не возврат сюда.
        ride(90, speed = 0f)
        nearest = emptyList()
        ride(5)
        assertNull(vm.drive.value)
        ride(5)
        assertNull(vm.drive.value?.station)
    }

    private companion object {
        const val ID = "spark:1"
    }
}
