package com.chargekg.app

import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.Route
import com.chargekg.app.domain.decodePolyline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteTest {
    @Test
    fun `линия Google разбирается`() {
        // Пример из описания формата.
        assertEquals(
            listOf(LatLng(38.5, -120.2), LatLng(40.7, -120.95), LatLng(43.252, -126.453)),
            decodePolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@"),
        )
        assertEquals(emptyList<LatLng>(), decodePolyline(""))
    }

    private val route = Route(
        listOf(LatLng(42.0, 74.0), LatLng(42.01, 74.0), LatLng(42.02, 74.0)), meters = 3000, seconds = 300,
    )

    @Test
    fun `остаток считается по доле пройденной линии`() {
        val p = route.progress(LatLng(42.005, 74.0))
        assertEquals(0.0, p.offM, 0.5)
        assertEquals(2250.0, p.leftM.toDouble(), 2.0)
        assertEquals(225.0, p.leftS.toDouble(), 1.0)
        assertEquals(0, route.progress(LatLng(42.02, 74.0)).leftM)
    }

    @Test
    fun `съезд с маршрута виден по расстоянию до линии`() {
        assertTrue(route.progress(LatLng(42.005, 74.002)).offM > 150)
    }

    @Test
    fun `на пути туда и обратно машина остаётся на своей половине`() {
        // Едем на север и возвращаемся той же улицей.
        val back = Route(listOf(LatLng(42.0, 74.0), LatLng(42.02, 74.0), LatLng(42.0, 74.0)), 4000, 400)
        assertEquals(0, back.snap(LatLng(42.005, 74.0), 0, 300.0).index)
        assertEquals(1, back.snap(LatLng(42.005, 74.0), 1, 3000.0).index)
        assertTrue(back.leftAt(1) > 2000)
    }

    @Test
    fun `дорога кончается раньше станции, стоящей во дворе`() {
        val yard = Route(listOf(LatLng(42.0, 74.0), LatLng(42.01, 74.0), LatLng(42.0103, 74.0)), 1100, 100)
        assertEquals(0.0, yard.progress(LatLng(42.01, 74.0)).roadM, 1.0)
        assertEquals(556.0, yard.progress(LatLng(42.005, 74.0)).roadM, 2.0)
        // Линии нет — конец дороги неизвестен, считаем до самой станции.
        val bare = Route(listOf(LatLng(42.0, 74.0), LatLng(42.01, 74.0)), 1100, 100)
        assertEquals(556.0, bare.progress(LatLng(42.005, 74.0)).roadM, 2.0)
    }
}
