package com.chargekg.app

import com.chargekg.app.domain.heading
import com.chargekg.app.domain.turn
import org.junit.Assert.assertEquals
import org.junit.Test

class HeadingTest {
    @Test
    fun `на ходу машина смотрит по курсу, а на светофоре не крутится`() {
        assertEquals(90f, heading(10f, reported = 90f, speed = 12f, shiftM = 12f, course = 88f), 0f)
        assertEquals(10f, heading(10f, reported = 250f, speed = 0.3f, shiftM = 1f, course = 250f), 0f)
    }

    @Test
    fun `без курса от телефона он считается по сдвигу, но не по дрожанию точки`() {
        assertEquals(270f, heading(0f, reported = null, speed = 0f, shiftM = 40f, course = -90f), 0f)
        assertEquals(45f, heading(45f, reported = null, speed = 0f, shiftM = 5f, course = 180f), 0f)
    }

    @Test
    fun `поворот идёт коротким путём через север`() {
        assertEquals(20f, turn(350f, 10f), 0.01f)
        assertEquals(-20f, turn(10f, 350f), 0.01f)
        assertEquals(0f, turn(90f, 90f), 0.01f)
    }
}
