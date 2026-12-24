package com.chargekg.app.data

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Одна попытка пройти проверку Cloudflare для Charge24. Открывает
 * невидимое окно с WebView и ждёт токен из его JS-моста.
 */
internal object Charge24Challenge {
    @Volatile
    private var pending: CompletableDeferred<String?>? = null

    suspend fun solve(context: Context, timeoutMs: Long = 35_000L): String? {
        val result = CompletableDeferred<String?>()
        pending = result
        try {
            val intent = Intent(context, Charge24ChallengeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            withContext(Dispatchers.Main) { context.startActivity(intent) }
            return withTimeoutOrNull(timeoutMs) { result.await() }
        } finally {
            if (pending === result) pending = null
        }
    }

    fun complete(token: String?) {
        pending?.complete(token)
    }
}
