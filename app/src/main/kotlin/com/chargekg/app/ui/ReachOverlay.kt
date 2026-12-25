package com.chargekg.app.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RectF
import androidx.compose.ui.graphics.toArgb
import com.chargekg.app.domain.Reach
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/** Подпись под меткой: сколько процентов останется, если поехать туда. */
class ReachLabel(val at: GeoPoint, val text: String, val reach: Reach)

/**
 * Подписи с остатком заряда. Налезающие друг на друга и на чужие метки не
 * рисуются: ближняя станция важнее, поэтому список приходит от ближних к
 * дальним.
 */
class ReachOverlay(private val density: Float) : Overlay() {
    var labels: List<ReachLabel> = emptyList()

    /** Все метки карты: подпись не должна закрывать чужую. */
    var pins: List<GeoPoint> = emptyList()

    private val px = Point()
    private val screen = Point()
    private val box = RectF()
    private val drawn = ArrayList<RectF>()
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        setShadowLayer(2f * density, 0f, density * 0.5f, 0x55000000)
    }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11.5f * density
        isFakeBoldText = true
    }

    override fun draw(c: Canvas, map: MapView, shadow: Boolean) {
        if (shadow || labels.isEmpty()) return
        drawn.clear()
        for (pin in pins) {
            onScreen(map, pin)
            if (screen.x < 0 || screen.y < 0 || screen.x > map.width || screen.y > map.height) continue
            val r = PIN_CORE_DP * density
            drawn += RectF(screen.x - r, screen.y - r, screen.x + r, screen.y + r)
        }
        for (label in labels) {
            onScreen(map, label.at)
            if (screen.x < 0 || screen.y < 0 || screen.x > map.width || screen.y > map.height) continue
            val half = ink.measureText(label.text) / 2 + 6 * density
            box.set(-half, 21 * density, half, 38 * density)
            box.offset(screen.x.toFloat(), screen.y.toFloat())
            if (drawn.any { RectF.intersects(it, box) }) continue
            drawn += RectF(box)
            box.offset((px.x - screen.x).toFloat(), (px.y - screen.y).toFloat())
            c.save()
            // Карта в поездке повёрнута, а читают подпись всегда прямо.
            c.rotate(-map.mapOrientation, px.x.toFloat(), px.y.toFloat())
            c.drawRoundRect(box, 9 * density, 9 * density, back)
            ink.color = reachColor(label.reach).toArgb()
            c.drawText(label.text, px.x.toFloat(), box.centerY() - (ink.ascent() + ink.descent()) / 2, ink)
            c.restore()
        }
    }

    /** Где точка на холсте ([px]) и где её видят на повёрнутой карте ([screen]). */
    private fun onScreen(map: MapView, at: GeoPoint) {
        map.projection.toPixels(at, px)
        map.projection.rotateAndScalePoint(px.x, px.y, screen)
    }

    private companion object {
        /** Полуразмер середины метки: край кольца подпись задеть может. */
        const val PIN_CORE_DP = 14f
    }
}
