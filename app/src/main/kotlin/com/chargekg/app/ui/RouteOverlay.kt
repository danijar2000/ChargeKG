package com.chargekg.app.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.Route
import com.chargekg.app.domain.Snap
import org.osmdroid.util.PointL
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Дальше от линии пройденное не стираем: машина едет другой дорогой. */
private const val TRIM_OFF_M = 60.0

/**
 * Докуда вперёд ищем машину на линии. Без предела разворот по той же улице
 * стёр бы весь путь туда и обратно разом.
 */
private const val TRIM_WINDOW_M = 300.0

/** Между стрелками на экране, dp. */
private const val ARROW_GAP = 40f

/**
 * Дорога до станции, как в навигаторах: толстая линия с обводкой и стрелками
 * по ходу. Пройденная часть исчезает под машиной.
 *
 * Не Polyline: линия укорачивается на каждом кадре движения, а стрелки должны
 * стоять на дороге, а не ползти вместе с её началом.
 */
class RouteOverlay(private val density: Float) : Overlay() {
    var route: Route? = null
        set(value) {
            field = value
            snap = Snap(0, 0.0, 0.0)
            projected = null
        }

    /** Где машина сейчас, с учётом плавного движения между точками GPS. */
    var car: LatLng? = null

    private var snap = Snap(0, 0.0, 0.0)
    private var projected: List<PointL>? = null

    private val path = Path()
    private val arrows = Path()
    private val at = PointL()

    private val casing = stroke(0xFF1B4DB3.toInt(), 13f)
    private val fill = stroke(0xFF3D86FF.toInt(), 9f)
    private val arrow = stroke(android.graphics.Color.WHITE, 2f)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }

    private fun stroke(argb: Int, dp: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = argb
        style = Paint.Style.STROKE
        strokeWidth = dp * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun draw(c: Canvas, map: MapView, shadow: Boolean) {
        val route = route ?: return
        val points = route.points
        if (shadow || points.size < 2) return
        trim(route)

        val projection = map.projection
        val all = projected ?: points.map { projection.toProjectedPixels(it.lat, it.lng, null) }
            .also { projected = it }
        val power = projection.projectedPowerDifference
        // Карта бывает повёрнута, поэтому видимое — круг, а не прямоугольник.
        val cx = map.width / 2f
        val cy = map.height / 2f
        val r = hypot(cx, cy) + 20f * density

        val raw = ARROW_GAP * density / projection.metersToPixels(1f)
        // Шаг кратен степени двойки: при плавном зуме стрелки не разъезжаются.
        val gapM = 2.0.pow(ceil(log2(raw.toDouble())))

        path.rewind()
        arrows.rewind()
        var x0 = 0f
        var y0 = 0f
        var connected = false
        for (i in snap.index until points.size) {
            projection.getLongPixelsFromProjected(all[i], power, false, at)
            val x1 = at.x.toFloat()
            val y1 = at.y.toFloat()
            if (i > snap.index) {
                val first = i - 1 == snap.index
                val t = if (first) snap.t.toFloat() else 0f
                val sx = x0 + (x1 - x0) * t
                val sy = y0 + (y1 - y0) * t
                val seen = max(sx, x1) > cx - r && min(sx, x1) < cx + r &&
                    max(sy, y1) > cy - r && min(sy, y1) < cy + r
                if (seen) {
                    if (!connected) path.moveTo(sx, sy)
                    path.lineTo(x1, y1)
                    addArrows(route.leftAt(i - 1), route.leftAt(i), t, gapM, x0, y0, x1, y1, cx, cy, r)
                }
                connected = seen
            }
            x0 = x1
            y0 = y1
        }
        c.drawPath(path, casing)
        c.drawPath(path, fill)
        c.drawPath(arrows, arrow)
        // Конец дороги: сама станция часто стоит во дворе, в стороне от неё.
        c.drawCircle(x0, y0, 8f * density, casing)
        c.drawCircle(x0, y0, 7f * density, dot)
    }

    private fun trim(route: Route) {
        val car = car ?: return
        var next = route.snap(car, snap.index, TRIM_WINDOW_M)
        if (next.offM > TRIM_OFF_M) next = route.snap(car)
        if (next.offM <= TRIM_OFF_M) snap = next
    }

    /** Стрелки стоят через равные метры от конца пути — машина их не двигает. */
    private fun addArrows(
        fromM: Double, toM: Double, skip: Float, gapM: Double,
        x0: Float, y0: Float, x1: Float, y1: Float,
        cx: Float, cy: Float, r: Float,
    ) {
        val len = fromM - toM
        if (len <= 0.0) return
        val angle = atan2(y1 - y0, x1 - x0)
        val dx = cos(angle) * 2.5f * density
        val dy = sin(angle) * 2.5f * density
        var left = ceil(toM / gapM) * gapM
        // Длинный отрезок трассы почти весь за экраном: начинаем с видимой части.
        val pxPerM = hypot(x1 - x0, y1 - y0) / len
        val hidden = (hypot(x1 - cx, y1 - cy) - r) / pxPerM
        if (hidden > 0) left = max(left, ceil((toM + hidden) / gapM) * gapM)
        while (left < fromM) {
            val t = ((fromM - left) / len).toFloat()
            if (t < skip) break
            val x = x0 + (x1 - x0) * t
            val y = y0 + (y1 - y0) * t
            if (hypot(x - cx, y - cy) > r) break
            arrows.moveTo(x - dx - dy, y - dy + dx)
            arrows.lineTo(x + dx * 0.6f, y + dy * 0.6f)
            arrows.lineTo(x - dx + dy, y - dy - dx)
            left += gapM
        }
    }
}
