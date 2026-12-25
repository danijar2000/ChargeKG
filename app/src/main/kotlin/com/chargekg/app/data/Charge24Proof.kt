package com.chargekg.app.data

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/** Источник station proof для запросов к Charge24. */
interface Charge24ProofSource {
    suspend fun get(): String
    fun invalidate()
}

/**
 * Station proof Charge24 — значение заголовка X-Turnstile-Token.
 *
 * Приложение Charge24 получает proof через Firebase App Check, чужому
 * приложению такой токен недоступен. Остаётся тот же путь, что у запасного
 * варианта самого Charge24: страница проверки Cloudflare в WebView отдаёт
 * turnstile-токен, а /open/station_proof меняет его на proof. Токен живёт
 * около 45 минут, поэтому хранится в памяти и настройках.
 */
class Charge24Proof(
    context: Context,
    private val client: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val uptime: () -> Long = SystemClock::elapsedRealtime,
) : Charge24ProofSource {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("charge24", Context.MODE_PRIVATE)
    private val asking = Mutex()

    /** Человек едет: окно ожидания закрыло бы карту и остановило место. */
    @Volatile
    var paused = false

    /** Когда окно показывали в последний раз. */
    private var checkedAt: Long? = null

    @Volatile
    private var token: String? = null

    @Volatile
    private var expiresAt: Long = 0L

    override suspend fun get(): String = asking.withLock {
        fresh()?.let { return@withLock it }

        if (paused) throw IOException("charge24: в поездке проверку не показываем")
        // Не вышло или отменили — не показываем окно снова каждую минуту.
        if (checkedAt?.let { uptime() - it < RETRY_MS } == true) {
            throw IOException("charge24: проверка была недавно")
        }
        checkedAt = uptime()
        val turnstile = Charge24Challenge.solve(appContext)
            ?: throw IOException("charge24: проверка Cloudflare не выдала токен")
        val proof = exchange(turnstile)
        save(proof)
        proof
    }

    override fun invalidate() {
        token = null
        expiresAt = 0L
        prefs.edit().remove(KEY_PROOF).apply()
    }

    private fun fresh(): String? {
        if (token == null) {
            val saved = prefs.getString(KEY_PROOF, null) ?: return null
            token = saved
            expiresAt = expiry(saved) ?: 0L
        }
        val current = token ?: return null
        // Как в приложении Charge24: токен считают истёкшим за минуту до e.
        return if (expiresAt - REFRESH_MARGIN_MS > clock()) current else null
    }

    private fun save(proof: String) {
        token = proof
        expiresAt = expiry(proof) ?: (clock() + FALLBACK_TTL_MS)
        prefs.edit().putString(KEY_PROOF, proof).apply()
    }

    private suspend fun exchange(turnstile: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("turnstile_token", turnstile)
            .toString()
            .toRequestBody(JSON)
        val request = Request.Builder()
            .url(PROOF_URL)
            .header("User-Agent", USER_AGENT)
            .post(body)
            .build()
        val raw = client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("charge24: station_proof ответил HTTP ${response.code}")
            }
            text
        }
        val answer = try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw IOException("charge24: не разобрать ответ station_proof", e)
        }
        val proof = answer.optString("proof").trim()
        if (answer.optInt("result") != 0 || proof.isEmpty()) {
            val message = answer.optString("message").trim()
            val suffix = if (message.isEmpty()) "" else ": $message"
            throw IOException("charge24: station_proof отклонён$suffix")
        }
        proof
    }

    private fun expiry(proof: String): Long? = try {
        val payload = proof.split('.').getOrNull(1) ?: return null
        val json = String(Base64.getUrlDecoder().decode(payload))
        val obj = JSONObject(json)
        val seconds = when {
            obj.has("e") -> obj.optDouble("e", 0.0)
            obj.has("exp") -> obj.optDouble("exp", 0.0)
            else -> 0.0
        }
        if (seconds.isFinite() && seconds > 0) (seconds * 1000).toLong() else null
    } catch (e: Exception) {
        Log.w(TAG, "не разобрать срок station proof", e)
        null
    }

    private companion object {
        const val TAG = "Charge24Proof"
        const val RETRY_MS = 10 * 60_000L
        const val PROOF_URL = "https://charge24.app/api/open/station_proof"
        const val USER_AGENT = "Charge24/4.3.3 (android)"
        const val KEY_PROOF = "proof"
        const val REFRESH_MARGIN_MS = 60_000L
        const val FALLBACK_TTL_MS = 5 * 60_000L
        val JSON = "application/json".toMediaType()
    }
}
