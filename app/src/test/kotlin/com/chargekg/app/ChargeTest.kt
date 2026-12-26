package com.chargekg.app

import com.chargekg.app.domain.Battery
import com.chargekg.app.domain.Mark
import com.chargekg.app.domain.Odometer
import com.chargekg.app.domain.Reach
import com.chargekg.app.domain.Usage
import com.chargekg.app.domain.arrival
import com.chargekg.app.domain.per100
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

    /** Проехать [km] с расходом [per100] на батарее 60 кВт·ч, показания раз в километр. */
    private fun Usage.ride(km: Int, per100: Double, minutesPerKm: Double = 1.0): Usage {
        var usage = this
        val from = last ?: Mark(10_000.0, 90.0, 0L).also { usage += it }
        for (i in 1..km) {
            usage += Mark(from.km + i, from.percent - i * per100 / 60, from.timeMs + (i * minutesPerKm * 60_000).toLong())
        }
        return usage
    }

    @Test
    fun `расход берётся из своих поездок, и свежие важнее`() {
        assertEquals(17.0, Usage().per100(60.0, usual = 17.0), 0.001)
        // Осень, потом семьдесят километров с печкой: прогноз почти догнал её.
        val winter = Usage().ride(100, 16.0).ride(70, 24.0)
        assertEquals(170.0, winter.km, 0.01)
        assertEquals(21.9, winter.per100(60.0, usual = 16.0), 0.1)
        assertEquals(winter, Usage.decode(winter.encode()))
        assertEquals(Usage(), Usage.decode(Usage().encode()))
    }

    @Test
    fun `стоянка и зарядка в расход не попадают`() {
        val usage = Usage().ride(20, 18.0)
        val stop = usage.last!!
        // Ночь на морозе съела пять процентов.
        val morning = usage + Mark(stop.km, stop.percent - 5, stop.timeMs + 8 * 3_600_000L)
        assertEquals(18.0, morning.ride(20, 18.0).per100(60.0, usual = 18.0), 0.01)
        // Зарядились на глазах у приложения.
        var charging = usage
        for (i in 1..40) charging += Mark(stop.km, stop.percent + i, stop.timeMs + i * 30_000L)
        assertEquals(18.0, charging.ride(20, 18.0).per100(60.0, usual = 18.0), 0.01)
        // Час ехали с закрытым приложением — это тоже дорога.
        val hidden = usage + Mark(stop.km + 60, stop.percent - 18, stop.timeMs + 3_600_000L)
        assertEquals(80.0, hidden.km, 0.01)
    }

    @Test
    fun `сбой счётчика не попадает в расход`() {
        val usage = Usage().ride(20, 18.0)
        assertEquals(usage.legs, (usage + Mark(9_000.0, 50.0, Long.MAX_VALUE)).legs)
        assertNull(Odometer(10_000.0, 90_000.0).per100)
    }
}
