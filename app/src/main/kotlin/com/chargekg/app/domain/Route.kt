package com.chargekg.app.domain

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

data class LatLng(val lat: Double, val lng: Double)

/** Метров по прямой; на городских расстояниях плоская земля точна. */
fun metersBetween(a: LatLng, b: LatLng): Double =
    hypot((b.lat - a.lat) * M_PER_DEG, (b.lng - a.lng) * M_PER_DEG * cos(Math.toRadians(a.lat)))

private const val M_PER_DEG = 111_320.0

/** Курс из [a] в [b], градусы от севера: 0..360. */
fun bearing(a: LatLng, b: LatLng): Float {
    val dx = (b.lng - a.lng) * cos(Math.toRadians(a.lat))
    return ((Math.toDegrees(atan2(dx, b.lat - a.lat)) + 360) % 360).toFloat()
}

/** Линия ведёт навстречу, если расходится с курсом сильнее. */
private const val AGAINST_DEG = 120f

/** Отрезки линии в этих пределах считаем дорогой, по которой едет машина. */
private const val SAME_ROAD_M = 40.0

/**
 * Где машина относительно маршрута: насколько в стороне и сколько осталось.
 * [roadM] — сколько осталось самой дороги: последний отрезок линии ведёт от
 * неё к станции, которая часто стоит во дворе.
 */
data class Progress(val offM: Double, val leftM: Int, val leftS: Int, val roadM: Double)

/** Место на линии: отрезок, доля его длины и насколько точка в стороне. */
data class Snap(val index: Int, val t: Double, val offM: Double)

class Route(val points: List<LatLng>, private val meters: Int, private val seconds: Int) {
    /** Сколько метров линии остаётся после каждой её точки. */
    private val tail = DoubleArray(points.size).also {
        for (i in points.size - 2 downTo 0) it[i] = it[i + 1] + metersBetween(points[i], points[i + 1])
    }

    /** Метров линии от точки [index] до конца. */
    fun leftAt(index: Int): Double = tail[index]

    /** Ближайшее место линии, начиная с отрезка [from] и не дальше [windowM] от него. */
    fun snap(at: LatLng, from: Int = 0, windowM: Double = Double.MAX_VALUE): Snap {
        var best = Snap(from, 0.0, Double.MAX_VALUE)
        for (i in from until points.size - 1) {
            if (tail[from] - tail[i] > windowM) break
            val here = snapTo(at, i)
            if (here.offM < best.offM) best = here
        }
        return best
    }

    /**
     * Машина едет по линии, но в обратную сторону. Если рядом есть и попутный
     * или поперечный отрезок — это петля или перекрёсток, и всё в порядке.
     */
    fun against(at: LatLng, course: Float): Boolean {
        var found = false
        // Первый и последний отрезки ведут от машины и к станции, а не по дороге.
        for (i in 1 until points.size - 2) {
            if (points[i] == points[i + 1]) continue
            if (snapTo(at, i).offM > SAME_ROAD_M) continue
            if (abs(turn(course, bearing(points[i], points[i + 1]))) <= AGAINST_DEG) return false
            found = true
        }
        return found
    }

    /** Ближайшее место отрезка [i]. */
    private fun snapTo(at: LatLng, i: Int): Snap {
        val kx = M_PER_DEG * cos(Math.toRadians(at.lat))
        val ax = (points[i].lng - at.lng) * kx
        val ay = (points[i].lat - at.lat) * M_PER_DEG
        val dx = (points[i + 1].lng - points[i].lng) * kx
        val dy = (points[i + 1].lat - points[i].lat) * M_PER_DEG
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
        return Snap(i, t, hypot(ax + dx * t, ay + dy * t))
    }

    fun progress(at: LatLng): Progress {
        val s = snap(at)
        val left = if (points.size < 2) 0.0
        else tail[s.index + 1] + (tail[s.index] - tail[s.index + 1]) * (1 - s.t)
        // Длину и время знает сервер, линия даёт лишь долю пройденного.
        val share = if (tail.isEmpty() || tail[0] == 0.0) 0.0 else left / tail[0]
        // Сервер не прислал линию — где кончается дорога, неизвестно.
        val road = if (points.size <= 2) left else (left - tail[points.size - 2]).coerceAtLeast(0.0)
        return Progress(s.offM, (meters * share).roundToInt(), (seconds * share).roundToInt(), road)
    }
}

/** Google polyline, пять знаков после запятой. */
fun decodePolyline(text: String): List<LatLng> {
    val out = ArrayList<LatLng>()
    var i = 0
    var lat = 0
    var lng = 0
    fun next(): Int {
        var shift = 0
        var value = 0
        while (i < text.length) {
            val b = text[i++].code - 63
            value = value or ((b and 0x1f) shl shift)
            shift += 5
            if (b < 0x20) break
        }
        return if (value and 1 != 0) (value shr 1).inv() else value shr 1
    }
    while (i < text.length) {
        lat += next()
        lng += next()
        out += LatLng(lat / 1e5, lng / 1e5)
    }
    return out
}
