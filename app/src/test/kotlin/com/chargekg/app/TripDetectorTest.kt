package com.chargekg.app

import com.chargekg.app.domain.TripDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TripDetectorTest {
    private val trip = TripDetector()
    private var now = 1_000_000L

    /** Секунды с одной скоростью, точка раз в секунду; ответ — по последней. */
    private fun ride(seconds: Int, speed: Float?, accuracy: Float = 5f): Boolean {
        var driving = false
        repeat(seconds) {
            now += 1_000
            driving = trip.onFix(now, speed, accuracy)
        }
        return driving
    }

    @Test
    fun `семь секунд езды — поездка`() {
        assertFalse(ride(6, 10f))
        assertTrue(ride(3, 10f))
    }

    @Test
    fun `пешком, без скорости и с плохой точностью поездка не начинается`() {
        assertFalse(ride(300, 1.5f))
        assertFalse(ride(300, null))
        assertFalse(ride(300, 15f, accuracy = 200f))
    }

    @Test
    fun `светофор не сбрасывает отсчёт, а долгая стоянка сбрасывает`() {
        ride(5, 10f)
        ride(40, 0f)
        assertTrue(ride(4, 10f))
        trip.restart()
        ride(5, 10f)
        ride(90, 0f)
        assertFalse(ride(4, 10f))
    }

    @Test
    fun `завершённая поездка не начинается снова до стоянки`() {
        ride(25, 10f)
        trip.mute()
        assertFalse(ride(120, 10f))
        ride(200, 0f)
        assertTrue(ride(25, 10f))
    }

    @Test
    fun `пропажа спутников не засчитывается за езду`() {
        ride(3, 10f)
        now += 50_000
        assertFalse(trip.onFix(now, 10f, 5f))
    }
}
