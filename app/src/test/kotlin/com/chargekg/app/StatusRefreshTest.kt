package com.chargekg.app

import androidx.test.core.app.ApplicationProvider
import com.chargekg.app.data.ChargeApi
import com.chargekg.app.data.DataOrigin
import com.chargekg.app.data.StationCache
import com.chargekg.app.data.StationRepository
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Обновление карты идёт за `/v2/status`: он в восемь с лишним раз легче
 * полного списка. Здесь проверяется, что лёгкий путь не врёт про занятость и
 * вовремя уступает место полному.
 */
@RunWith(RobolectricTestRunner::class)
class StatusRefreshTest {

    private lateinit var server: MockWebServer
    private lateinit var cache: StationCache
    private lateinit var repo: StationRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        cache = StationCache(context)
        cache.clear()
        repo = StationRepository(ChargeApi(OkHttpClient(), server.url("/")), cache)
    }

    @After
    fun tearDown() {
        cache.clear()
        server.shutdown()
    }

    private fun paths(count: Int): List<String> =
        (1..count).map { server.takeRequest().path.orEmpty() }

    private fun full(free: Int, total: Int) = pbStations(pbStation(free = free, total = total))

    private fun status(free: Int?, total: Int) = pbStatuses(pbStatus(free = free, total = total))

    @Test
    fun `первое обновление берёт полный список, следующее — только занятость`() = runTest {
        server.enqueue(proto(full(2, 3), "\"full\""))
        repo.refresh()
        server.enqueue(proto(status(1, 3), "\"st\""))
        repo.refresh()

        assertEquals(listOf("/v2/stations", "/v2/status"), paths(2))
        assertEquals(1, repo.state.value.stations.single().free)
        // Справочные поля пришли из полного ответа и никуда не делись.
        assertEquals("Вефа", repo.state.value.stations.single().name)
        assertEquals(1, repo.state.value.stations.single().connectors.size)
    }

    @Test
    fun `изменившееся число портов уводит за полным списком`() = runTest {
        server.enqueue(proto(full(2, 3), "\"full\""))
        repo.refresh()

        // У станции стало четыре порта: значит поменялся и состав разъёмов.
        // Наложить занятость на старый список нельзя — кольцо метки рисовалось
        // бы по старому количеству, молча и неделями.
        server.enqueue(proto(status(1, 4), "\"st\""))
        server.enqueue(proto(full(1, 4), "\"full2\""))
        repo.refresh()

        assertEquals(listOf("/v2/stations", "/v2/status", "/v2/stations"), paths(3))
        assertEquals(4, repo.state.value.stations.single().total)
    }

    @Test
    fun `незнакомая станция уводит за полным списком`() = runTest {
        server.enqueue(proto(full(2, 3), "\"full\""))
        repo.refresh()

        val two = pbStatuses(pbStatus(free = 1, total = 3), pbStatus("spark:9", free = 2, total = 2))
        server.enqueue(proto(two, "\"st\""))
        server.enqueue(proto(full(1, 3), "\"full2\""))
        repo.refresh()

        assertEquals(listOf("/v2/stations", "/v2/status", "/v2/stations"), paths(3))
    }

    @Test
    fun `устаревшая занятость приходит как неизвестная, а не как ноль`() = runTest {
        server.enqueue(proto(full(2, 3), "\"full\""))
        repo.refresh()
        server.enqueue(proto(status(null, 3), "\"st\""))
        repo.refresh()

        val station = repo.state.value.stations.single()
        assertNull(station.free)
        assertTrue(station.unknownBusy)
        // Станция остаётся в выдаче: адрес и разъёмы не протухают.
        assertEquals(3, station.total)
    }

    @Test
    fun `304 на занятость воскрешает её из кэша после холодного старта`() = runTest {
        server.enqueue(proto(full(2, 3), "\"full\""))
        repo.refresh()
        server.enqueue(proto(status(1, 3), "\"st\""))
        repo.refresh()
        paths(2)

        // Новый запуск: станции читаются из кэша с намеренно обнулённой
        // занятостью, потому что она могла устареть за ночь.
        val cold = StationRepository(ChargeApi(OkHttpClient(), server.url("/")), cache)
        cold.loadFromCache()
        assertNull(cold.state.value.stations.single().free)
        assertEquals(DataOrigin.CACHE, cold.state.value.origin)

        // Сервер подтверждает тот же слепок занятости — значит лежащая рядом
        // копия сегодняшняя, и её можно показать как настоящую.
        server.enqueue(MockResponse().setResponseCode(304))
        cold.refresh()

        val request: RecordedRequest = server.takeRequest()
        assertEquals("/v2/status", request.path)
        assertEquals("\"st\"", request.getHeader("If-None-Match"))
        assertEquals(1, cold.state.value.stations.single().free)
        assertEquals(DataOrigin.NETWORK, cold.state.value.origin)
    }

    @Test
    fun `сервер без слепка занятости не ломает обновление`() = runTest {
        server.enqueue(proto(full(2, 3), "\"full\""))
        repo.refresh()

        // Приложение обновляется само и может оказаться новее сервера. Ошибку
        // за это показывать не за что — просто берём полный список.
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(proto(full(1, 3), "\"full2\""))
        repo.refresh()

        assertEquals(listOf("/v2/stations", "/v2/status", "/v2/stations"), paths(3))
        assertNull(repo.state.value.error)
        assertEquals(1, repo.state.value.stations.single().free)
    }

    @Test
    fun `новый полный список выбрасывает сохранённую занятость`() = runTest {
        server.enqueue(proto(full(2, 3), "\"full\""))
        repo.refresh()
        server.enqueue(proto(status(1, 3), "\"st\""))
        repo.refresh()
        paths(2)

        // Список станций сменился — прежняя занятость относилась к другому
        // составу, и её ETag подтверждал бы чужие числа.
        server.enqueue(proto(status(1, 9), "\"st2\""))
        server.enqueue(proto(full(1, 9), "\"full2\""))
        repo.refresh()
        paths(2)

        assertNull(cache.statusEtag)
    }
}
