package com.chargekg.app

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.chargekg.app.data.Charge24Challenge
import com.chargekg.app.data.Charge24Proof
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.IOException

/** Когда можно показывать окно ожидания Charge24, а когда нельзя. */
@RunWith(RobolectricTestRunner::class)
class Charge24ProofTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private var now = 1_000_000L
    private val proof = Charge24Proof(app, OkHttpClient(), uptime = { now })

    /** Спросить пропуск и сразу отменить; показалось ли окно. */
    private fun windowShown(): Boolean = runBlocking {
        val asked = async(Dispatchers.Default) { runCatching { proof.get() } }
        var shown = false
        while (!asked.isCompleted) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (shadowOf(app).nextStartedActivity != null) {
                shown = true
                Charge24Challenge.complete(null)
            }
            Thread.sleep(5)
            yield()
        }
        assertTrue(asked.await().exceptionOrNull() is IOException)
        shown
    }

    @Test
    fun `в поездке окно не появляется`() {
        proof.paused = true
        assertFalse(windowShown())
        proof.paused = false
        assertTrue(windowShown())
    }

    @Test
    fun `после отмены окно не возвращается десять минут`() {
        assertTrue(windowShown())
        now += 60_000
        assertFalse(windowShown())
        now += 10 * 60_000
        assertTrue(windowShown())
    }
}
