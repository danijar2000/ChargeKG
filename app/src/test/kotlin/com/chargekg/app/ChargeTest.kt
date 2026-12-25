package com.chargekg.app

import com.chargekg.app.domain.Battery
import com.chargekg.app.domain.Odometer
import com.chargekg.app.domain.Reach
import com.chargekg.app.domain.arrival
import com.chargekg.app.domain.averagePer100
import com.chargekg.app.domain.plusReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChargeTest {
    private fun at(percent: Double) = Battery(percent, capacityKwh = 60.0, per100 = 18.0)

    @Test
    fun `запас хода и остаток у станции`() {
        assertEquals(167, at(50.0).rangeKm)
        // 100 км — это 18 кВт·ч, то есть 30 % батареи.
        val a = at(80.0).arrival(100_000.0)
        assertEquals(50, a.percent)
        assertEquals(30.0, a.needPercent, 0.001)
        assertEquals(Reach.OK, a.reach)
    }

    @Test
    fun `чем меньше остаток, тем строже ответ`() {
        assertEquals(Reach.OK, at(45.0).arrival(100_000.0).reach)
        assertEquals(Reach.LOW, at(40.0).arrival(100_000.0).reach)
        assertEquals(Reach.RISK, at(33.0).arrival(100_000.0).reach)
        val no = at(27.0).arrival(100_000.0)
        assertEquals(Reach.NO, no.reach)
        assertEquals(0, no.percent)
        assertEquals(10, no.shortKm)
    }

    @Test
    fun `расход берётся из последних километров, а пока их мало - за всё время`() {
        val start = Odometer(10_000.0, 1_700.0)
        var window = emptyList<Odometer>().plusReading(start)
        assertEquals(17.0, averagePer100(window, start)!!, 0.001)
        for (km in 1..20) window = window.plusReading(Odometer(10_000.0 + km, 1_700.0 + km * 0.25))
        assertEquals(25.0, averagePer100(window, Odometer(10_020.0, 1_705.0))!!, 0.001)
    }

    @Test
    fun `сбой счётчика не попадает в расход`() {
        val start = Odometer(10_000.0, 1_700.0)
        val back = Odometer(9_000.0, 1_700.0)
        assertEquals(listOf(back), listOf(start).plusReading(back))
        assertNull(averagePer100(emptyList(), Odometer(10_000.0, 90_000.0)))
    }
}
