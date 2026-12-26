package com.chargekg.app

import com.chargekg.app.domain.HeadingTracker
import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.Route
import com.chargekg.app.domain.turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadingTest {
    private val tracker = HeadingTracker()
    private var now = 0L

    /** Точка в [north] и [east] метрах от начала. */
    private fun point(north: Double, east: Double = 0.0) = LatLng(42.8 + north / 111_320, 74.6 + east / 81_680)

    private fun fix(at: LatLng, reported: Float?, speed: Float?) =
        tracker.onFix(at, now.also { now += 1_000 }, reported, speed, 5f)

    @Test
    fun `на светофоре и в пробке курс остаётся прежним`() {
        assertNull(tracker.course(now))
        fix(point(0.0), 90f, 12f)
        fix(point(0.0), 250f, 0.3f)
        assertEquals(90f, tracker.shown, 0f)
        assertEquals(90, tracker.course(now))
        // Ползём: рисуем по спутникам, а дорогу строим по верному курсу.
        fix(point(0.0), 110f, 2f)
        assertEquals(110f, tracker.shown, 0f)
        assertEquals(90, tracker.course(now))
        // Долго стояли — могли и развернуться.
        assertNull(tracker.course(now + 10 * 60_000))
    }

    @Test
    fun `машина не сообщает курс и скорость — он считается по пути`() {
        // Восемь метров в секунду на запад: за одну точку сдвига не хватает.
        for (i in 0..5) fix(point(0.0, east = -8.0 * i), null, null)
        assertEquals(270f, tracker.shown, 1f)
        assertEquals(270, tracker.course(now))
        // Дрожание точки на стоянке курс не меняет.
        for (i in 0..5) fix(point(if (i % 2 == 0) 6.0 else 0.0, east = -40.0), null, null)
        assertEquals(270f, tracker.shown, 1f)
    }

    @Test
    fun `линия навстречу машине — это маршрут назад`() {
        val south = Route((0..10).map { point(-100.0 * it) }, 1_000, 100)
        assertTrue(south.against(point(-450.0, east = 8.0), 0f))
        assertFalse(south.against(point(-450.0), 180f))
        assertFalse(south.against(point(-450.0), 90f))
        assertFalse(south.against(point(-450.0, east = 200.0), 0f))
        // Петля: вперёд до перекрёстка и обратно по той же улице.
        val loop = Route((0..5).map { point(100.0 * it) } + (4 downTo -5).map { point(100.0 * it, east = 12.0) }, 1_500, 150)
        assertFalse(loop.against(point(250.0), 0f))
    }

    @Test
    fun `поворот идёт коротким путём через север`() {
        assertEquals(20f, turn(350f, 10f), 0.01f)
        assertEquals(-20f, turn(10f, 350f), 0.01f)
        assertEquals(0f, turn(90f, 90f), 0.01f)
    }
}
