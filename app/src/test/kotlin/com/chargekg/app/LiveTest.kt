package com.chargekg.app

import androidx.test.core.app.ApplicationProvider
import com.chargekg.app.data.ChargeApi
import com.chargekg.app.data.LiveSources
import com.chargekg.app.data.LiveUpdater
import com.chargekg.app.data.Network
import com.chargekg.app.data.PortState
import com.chargekg.app.data.PortStatus
import com.chargekg.app.data.Presence
import com.chargekg.app.data.StationCache
import com.chargekg.app.data.StationRepository
import com.chargekg.app.data.parseLive
import com.chargekg.app.pb.HelloResponse
import com.chargekg.app.pb.ReportResponse
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Под Robolectric: ответы сетей — JSON, а org.json в android.jar — заглушка,
 * чьи методы молча возвращают null.
 */
@RunWith(RobolectricTestRunner::class)
class LiveTest {
    private lateinit var server: MockWebServer
    private lateinit var cache: StationCache
    private lateinit var repo: StationRepository
    private lateinit var live: LiveUpdater

    private var now = 1_000_000L
    private val paths = CopyOnWriteArrayList<String>()
    private var spark = MockResponse().setBody(sparkBody("CHARGING", "AVAILABLE"))
    private var status = proto(pbStatuses(pbStatus(free = 2, total = 2)))

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.path.orEmpty()
                return when (request.path) {
                    "/v2/stations" -> proto(STATIONS)
                    "/v2/status" -> status
                    "/v2/hello" -> proto(HelloResponse.getDefaultInstance())
                    "/v2/reports" -> proto(ReportResponse.getDefaultInstance(), code = 202)
                    "/spark" -> spark
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }
        server.start()
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        cache = StationCache(context).apply { clear() }
        val http = OkHttpClient()
        val api = ChargeApi(http, server.url("/"))
        repo = StationRepository(api, cache) { now }
        val urls = mapOf(Network.SPARK to server.url("/spark").toString(), Network.EVION to server.url("/evion").toString())
        live = LiveUpdater(LiveSources(http, urls), repo, api, Presence(context, api)) { now }
    }

    @After
    fun tearDown() {
        cache.clear()
        server.shutdown()
    }

    private fun first() = repo.state.value.stations.first { it.id == "spark:1" }

    @Test
    fun `ответ сети ложится на карту и уходит на сервер`() = runTest {
        repo.refresh()
        assertEquals(2, first().free)
        live.refresh(setOf(Network.SPARK))

        assertEquals(1, first().free)
        assertEquals(1, first().busy)
        assertEquals(listOf("/v2/stations", "/spark", "/v2/hello", "/v2/reports"), paths.toList())
    }

    @Test
    fun `станция с неизвестным портом не пересчитывается`() = runTest {
        repo.refresh()
        live.refresh(setOf(Network.SPARK))
        // У второй станции сеть назвала один порт из двух: счёт по половине врал бы.
        assertEquals(1, repo.state.value.stations.first { it.id == "spark:2" }.free)
        assertEquals(1, repo.state.value.stations.first { it.id == "spark:2" }.busy)
    }

    @Test
    fun `обновление с сервера не откатывает свежий ответ сети, пока он не устарел`() = runTest {
        repo.refresh()
        live.refresh(setOf(Network.SPARK))
        status = proto(pbStatuses(pbStatus(free = 2, total = 2), pbStatus("spark:2", free = 1, total = 2)))

        repo.refresh()
        assertEquals(1, first().free)

        now += 4 * 60_000
        repo.refresh()
        assertEquals(2, first().free)
    }

    @Test
    fun `сеть спрашивают не чаще раза в минуту`() = runTest {
        repo.refresh()
        live.refresh(setOf(Network.SPARK))
        live.refresh(setOf(Network.SPARK))
        assertEquals(1, paths.count { it == "/spark" })
        now += 61_000
        live.refresh(setOf(Network.SPARK))
        assertEquals(2, paths.count { it == "/spark" })
    }

    @Test
    fun `отказ сетей не виден и ничего не отправляет`() = runTest {
        repo.refresh()
        spark = MockResponse().setResponseCode(503)
        live.refresh(setOf(Network.SPARK, Network.EVION, Network.CHARGE24))
        assertEquals(2, first().free)
        assertNull(repo.state.value.error)
        assertTrue(paths.none { it == "/v2/reports" })
    }

    @Test
    fun `EVOX спрашивают с номером приложения — без него сеть отвечает отказом`() = runTest {
        MockWebServer().use { evox ->
            evox.enqueue(
                MockResponse().setBody(
                    """{"Data":[{"ChargePointId":"cp","Status":"AVAILABLE",
                        "Connectors":[{"Id":"c","StatusForUser":"AVAILABLE"}]}]}"""
                )
            )
            val sources = LiveSources(OkHttpClient(), mapOf(Network.EVOX to evox.url("/").toString()))
            assertEquals(listOf("evox:cp#c"), sources.fetch(Network.EVOX).map { it.id })
            assertEquals("77777777-5933-4ae9-a001-38d33334f9e1", evox.takeRequest().getHeader("MobileAppId"))
        }
    }

    @Test
    fun `идентификаторы разъёмов собираются так же, как на сервере`() {
        fun one(network: Network, body: String) = parseLive(network, body).single()
        assertEquals(
            PortStatus("weway:7#3", "available", PortState.FREE),
            one(Network.WEWAY, """{"items":[{"id":7,"connectors":[{"items":[
                {"status":"available","ocpp_16_id":3},{"status":"available","ocpp_16_id":null}]}]}]}"""),
        )
        assertEquals(
            PortStatus("evion:ab#cd", "Preparing", PortState.BUSY),
            one(Network.EVION, """[{"_id":"ab","evses":[{"connectors":[{"_id":"cd","status":"Preparing"}]}]}]"""),
        )
        assertEquals(
            PortStatus("redpay:loc-1#st-2-1", "available", PortState.OFFLINE),
            one(Network.REDPAY, """{"success":true,"locations":[{"id":"loc-1","stations":[
                {"id":"st-2","status":"Maintenance","connectors":[{"connector_number":1,"status":"available"}]}]}]}"""),
        )
        assertEquals(
            PortStatus("ecoauto:x#2", "free", PortState.OFFLINE),
            one(Network.ECOAUTO, """{"items":[{"id":"x","online":false,"connectors":[{"connector_id":2,"status":"free"}]}]}"""),
        )
        // Стойка NO_CONNECT: коннектор отдал AVAILABLE, но станция без связи.
        assertEquals(
            PortStatus("evox:cp#c1", "AVAILABLE", PortState.OFFLINE),
            one(Network.EVOX, """{"Data":[{"ChargePointId":"cp","Status":"NO_CONNECT",
                "Connectors":[{"Id":"c1","StatusForUser":"AVAILABLE"}]}]}"""),
        )
    }

    private companion object {
        val STATIONS = pbStations(
            pbStation(free = 2, busy = 0, total = 2, connectors = listOf("spark:1#1", "spark:1#2")),
            pbStation("spark:2", free = 1, busy = 1, total = 2, connectors = listOf("spark:2#1", "spark:2#2")),
        )

        fun sparkBody(a: String, b: String) = """{"data":{"ChargingStations":[
            {"id":"1","connected":true,"evses":[{"connectors":[{"id":"1","status":"$a"},{"id":2,"status":"$b"}]}]},
            {"id":"2","evses":[{"connectors":[{"id":"1","status":"AVAILABLE"}]}]}]}}"""
    }
}
