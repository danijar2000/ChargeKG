package com.chargekg.app.data

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.chargekg.app.ChargeKgApp
import com.chargekg.app.R
import com.chargekg.app.container
import com.chargekg.app.util.withLocale
import org.json.JSONObject

/**
 * Окно ожидания, пока идёт проверка Charge24: страница station_challenge рисует
 * Turnstile и отдаёт токен в ReactNativeWebView.postMessage. Карта под окном всё
 * равно не отвечает, поэтому человеку сказано, чего он ждёт, и ожидание можно
 * отменить. Если Cloudflare попросит нажать галочку, она появится вместо
 * индикатора. Закрывается само через 30 секунд.
 */
class Charge24ChallengeActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var progress: ProgressBar
    private val timeout = Handler(Looper.getMainLooper())
    private var finished = false

    override fun attachBaseContext(newBase: Context) {
        val app = newBase.applicationContext as ChargeKgApp
        super.attachBaseContext(newBase.withLocale(app.language()))
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.transparent)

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
        // Пустую страницу проверки не показываем: на её месте крутится индикатор.
        web.alpha = 0f
        setContentView(waiting())
        timeout.postDelayed({ finishWith(null) }, TIMEOUT_MS)
        web.loadUrl(CHALLENGE_URL)
    }

    /** Затемнение и карточка по центру: заголовок, индикатор, отмена. */
    private fun waiting(): View {
        val dark = when (container.settings.current.theme) {
            ThemeMode.DARK -> true
            ThemeMode.LIGHT -> false
            ThemeMode.SYSTEM -> resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
        val ink = if (dark) 0xFFE6E1E5.toInt() else 0xFF1C1B1F.toInt()
        val accent = if (dark) 0xFFA8C7FA.toInt() else 0xFF2F6FED.toInt()

        progress = ProgressBar(this).apply { indeterminateTintList = ColorStateList.valueOf(accent) }
        val title = TextView(this).apply {
            setText(R.string.charge24_wait_title)
            setTextColor(ink)
            textSize = 18f
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTypeface(typeface, Typeface.BOLD)
        }
        val cancel = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            setText(R.string.btn_cancel)
            setTextColor(accent)
            isAllCaps = false
            textSize = 16f
            setOnClickListener { finishWith(null) }
        }
        val slot = FrameLayout(this).apply {
            addView(web, FrameLayout.LayoutParams(dp(320), dp(100), Gravity.CENTER))
            addView(progress, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(if (dark) 0xFF2B2930.toInt() else Color.WHITE)
            }
            setPadding(dp(8), dp(24), dp(8), dp(12))
            addView(title)
            // Ширину карточки держит место под галочку: ей нужно 320dp.
            addView(slot, LinearLayout.LayoutParams(dp(320), dp(100)))
            addView(cancel, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply { topMargin = dp(8) })
        }
        return ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0x66000000)
            addView(
                FrameLayout(context).apply {
                    addView(card, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
                }
            )
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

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
            "interaction-required" -> {
                web.alpha = 1f
                progress.visibility = View.GONE
            }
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
        // Свернули или нажали «Назад» — ответа не будет, ждать его незачем.
        if (isFinishing) finishWith(null)
        super.onDestroy()
    }

    private companion object {
        const val CHALLENGE_URL = "https://charge24.app/api/open/station_challenge?host=root"
        const val TIMEOUT_MS = 30_000L
    }
}
