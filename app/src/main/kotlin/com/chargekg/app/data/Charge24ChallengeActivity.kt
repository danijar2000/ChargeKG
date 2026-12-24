package com.chargekg.app.data

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject

/**
 * Невидимое окно проверки Charge24: страница station_challenge рисует
 * Turnstile и отдаёт токен в ReactNativeWebView.postMessage. Обычно проверка
 * проходит сама; если Cloudflare попросит нажать галочку, окно становится
 * видимым. Закрывается само через 30 секунд.
 */
class Charge24ChallengeActivity : Activity() {
    private lateinit var web: WebView
    private val timeout = Handler(Looper.getMainLooper())
    private var finished = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.transparent)

        val density = resources.displayMetrics.density
        val root = FrameLayout(this)
        web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "ReactNativeWebView")
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) finishWith(null)
            }
        }
        root.addView(
            web,
            FrameLayout.LayoutParams(
                (320 * density).toInt(),
                (100 * density).toInt(),
                Gravity.CENTER,
            ),
        )
        // До интерактивной проверки окно не должно мешать: Turnstile проходит
        // в фоне, а альфа не выключает JS и отрисовку страницы.
        web.alpha = 0f
        setContentView(root)
        timeout.postDelayed({ finishWith(null) }, TIMEOUT_MS)
        web.loadUrl(CHALLENGE_URL)
    }

    private inner class Bridge {
        @JavascriptInterface
        fun postMessage(message: String) {
            runOnUiThread { onMessage(message) }
        }
    }

    private fun onMessage(message: String) {
        val data = try {
            JSONObject(message)
        } catch (_: Exception) {
            return
        }
        when (data.optString("type")) {
            "success" -> finishWith(data.optString("token").takeIf { it.isNotBlank() })
            "interaction-required" -> web.alpha = 1f
            "error" -> finishWith(null)
        }
    }

    private fun finishWith(token: String?) {
        if (finished) return
        finished = true
        timeout.removeCallbacksAndMessages(null)
        Charge24Challenge.complete(token)
        finish()
    }

    override fun onDestroy() {
        timeout.removeCallbacksAndMessages(null)
        if (::web.isInitialized) {
            web.removeJavascriptInterface("ReactNativeWebView")
            web.destroy()
        }
        super.onDestroy()
    }

    private companion object {
        const val CHALLENGE_URL = "https://charge24.app/api/open/station_challenge?host=root"
        const val TIMEOUT_MS = 30_000L
    }
}
