package com.chargekg.app

import com.chargekg.app.ui.carOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class CarOffsetTest {
    @Test
    fun `машина в нижней части экрана`() {
        assertEquals(250, carOffset(height = 1000, floor = 1000, margin = 96))
    }

    @Test
    fun `полоса поездки машину не закрывает`() {
        assertEquals(104, carOffset(height = 1000, floor = 700, margin = 96))
    }

    @Test
    fun `на низком экране машина не поднимается выше середины`() {
        assertEquals(0, carOffset(height = 400, floor = 220, margin = 96))
    }
}
