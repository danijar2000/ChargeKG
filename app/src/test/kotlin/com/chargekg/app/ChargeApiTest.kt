package com.chargekg.app

import com.chargekg.app.data.ApiException
import com.chargekg.app.data.ChargeApi
import com.chargekg.app.data.ConnectorType
import com.chargekg.app.data.LiveReport
import com.chargekg.app.data.Network
import com.chargekg.app.data.PortState
import com.chargekg.app.data.PortStatus
import com.chargekg.app.data.StationsFetch
import com.chargekg.app.data.parseStations
import com.chargekg.app.domain.Filters
import com.chargekg.app.pb.Connector
import com.chargekg.app.pb.ConnectorState
import com.chargekg.app.pb.Error
import com.chargekg.app.pb.HelloRequest
import com.chargekg.app.pb.HelloResponse
import com.chargekg.app.pb.MergedStation
import com.chargekg.app.pb.NearestList
import com.chargekg.app.pb.ReportRequest
import com.chargekg.app.pb.ReportResponse
import com.chargekg.app.pb.StationList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.zip.GZIPInputStream

class ChargeApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ChargeApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = ChargeApi(OkHttpClient(), server.url("/"))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `список станций запрашивается без параметров`() = runTest {
        server.enqueue(proto(STATIONS, "\"abc\""))
        val fetch = api.stations(null)

        val request = server.takeRequest()
        // Любой параметр уводит сервер со слепка в памяти на сборку из базы,
        // где нет ни ETag, ни готового gzip.
        assertEquals("/v2/stations", request.path)
        assertNull(request.getHeader("If-None-Match"))

        assertTrue(fetch is StationsFetch.Fresh)
        assertEquals("\"abc\"", (fetch as StationsFetch.Fresh).etag)
    }

    @Test
    fun `сохранённый ETag уходит условным запросом, а 304 не приносит тела`() = runTest {
        server.enqueue(MockResponse().setResponseCode(304))
        val fetch = api.stations("\"abc\"")

        assertEquals("\"abc\"", server.takeRequest().getHeader("If-None-Match"))
        assertTrue(fetch is StationsFetch.NotModified)
    }

    @Test
    fun `ошибка показывается пояснением сервера, а не голым кодом`() = runTest {
        server.enqueue(
            proto(
                Error.newBuilder().setCode("not_ready").setMessage("данные ещё не загружены").build(),
                code = 503,
            )
        )
        val error = runCatching { api.stations(null) }.exceptionOrNull()
        assertTrue(error is ApiException)
        assertEquals("данные ещё не загружены", error?.message)
    }

    @Test
    fun `фильтры превращаются в параметры ближайших`() = runTest {
        server.enqueue(proto(NearestList.newBuilder().setRouted(true).build()))
        api.nearest(42.8, 74.6, Filters(networksOff = setOf("weway"), onlyFree = true))

        val path = server.takeRequest().path.orEmpty()
        assertTrue(path.startsWith("/v2/nearest"))
        assertTrue(path.contains("lat=42.8"))
        assertTrue(path.contains("free=1"))
        assertTrue(path.contains("network=spark%2Cevion%2Ccharge24"))
    }

    @Test
    fun `приветствие и отчёт уходят сжатым protobuf`() = runTest {
        server.enqueue(proto(HelloResponse.newBuilder().setIsNew(true).build()))
        assertTrue(api.hello(HelloRequest.newBuilder().setInstallId("i").setAppVersion("0.6.0").build()))
        val hello = server.takeRequest()
        assertEquals("/v2/hello", hello.path)
        assertEquals("application/x-protobuf", hello.getHeader("Content-Type"))
        assertEquals("0.6.0", HelloRequest.parseFrom(unzip(hello)).appVersion)

        server.enqueue(proto(ReportResponse.newBuilder().setAccepted(1).build(), code = 202))
        val ports = listOf(PortStatus("spark:1#1", "AVAILABLE", PortState.FREE))
        api.report("i", listOf(LiveReport(Network.SPARK, at = 1_000, ports)), now = 3_500)
        val sent = ReportRequest.parseFrom(unzip(server.takeRequest())).getNetworks(0)
        assertEquals("spark", sent.network)
        assertEquals(2_500, sent.ageMs)
        assertEquals(ConnectorState.CONNECTOR_STATE_FREE, sent.getConnectors(0).state)
    }

    private fun unzip(request: RecordedRequest): ByteArray {
        assertEquals("gzip", request.getHeader("Content-Encoding"))
        return GZIPInputStream(request.body.inputStream()).readBytes()
    }

    @Test
    fun `устаревшая занятость разбирается как неизвестная, а не как ноль`() {
        val stations = parseStations(STATIONS.toByteArray()).stations
        val stale = stations.first { it.id == "weway:9" }
        assertNull(stale.free)
        assertTrue(stale.unknownBusy)
        // Станция при этом остаётся в выдаче: адрес, разъёмы и цены не протухают.
        assertEquals(2, stale.total)
    }

    @Test
    fun `разбор станции сохраняет всё, что нужно карточке`() {
        val station = parseStations(STATIONS.toByteArray()).stations.first()
        assertEquals(Network.SPARK, station.network)
        assertEquals(3, station.free)
        assertEquals(listOf("Скидка 10 % ночью"), station.promotions)
        assertEquals(ConnectorType.GBT_DC, station.connectors[0].type)
        assertEquals(120.0, station.connectors[0].power, 0.001)
        // Цена может отсутствовать — это не ноль.
        assertNull(station.connectors[1].price)
        assertEquals("АС Тип 2", station.connectors[1].rawType)
        assertNull(station.connectors[1].type)
        assertEquals(2, station.mergedCount)
        assertEquals("spark:2", station.merged[0].id)
    }

    private companion object {
        val STATIONS: StationList = pbStations(
            pbStation(free = 3, total = 4, connectors = emptyList()).toBuilder()
                .addPromotions("Скидка 10 % ночью")
                .setParts(2)
                .addMerged(MergedStation.newBuilder().setId("spark:2").setName("Вефа 2").setTotal(2))
                .addConnectors(Connector.newBuilder().setId("c1").setType("GBT_DC").setPower(120.0).setPrice(14.5))
                .addConnectors(Connector.newBuilder().setId("c2").setType("UNKNOWN").setRawType("АС Тип 2").setPower(7.0))
                .build(),
            pbStation("weway:9", free = null, total = 2),
        )
    }
}
