package com.chargekg.app.domain

import kotlin.math.roundToInt

/**
 * Ниже этой скорости (м/с) курсу спутников верить нельзя: у стоящей машины он
 * случайный, и она крутилась бы на светофоре.
 */
private const val SHOW_SPEED = 1.5f

/** А с этой он верен настолько, что по нему можно строить дорогу. */
private const val SURE_SPEED = 3f

/** Сдвиг, по которому курс считается сам, если телефон его не сообщил. */
private const val MIN_SHIFT_M = 15.0

/** Дольше этого стояли — могли и развернуться, прежнему курсу не верим. */
private const val KEEP_MS = 5 * 60_000L

/**
 * Куда смотрит машина. На светофоре и в пробке курс остаётся прежним: иначе
 * дорога построилась бы в любую сторону, чаще всего разворотом назад.
 */
class HeadingTracker {
    /** Курс для рисования, градусы. */
    var shown = 0f
        private set

    private var sure: Float? = null
    private var sureAt = 0L
    private var anchor: LatLng? = null

    /** [reported], [speed] — null, если телефон их не сообщил. */
    fun onFix(at: LatLng, timeMs: Long, reported: Float?, speed: Float?, accuracyM: Float) {
        val from = anchor ?: at.also { anchor = it }
        if (reported != null && speed != null) {
            if (speed >= SHOW_SPEED) shown = reported
            if (speed < SURE_SPEED) return
            trust(reported, at, timeMs)
        } else if (speed == null || speed >= SHOW_SPEED) {
            // Сдвиг копится от опорной точки: за секунду в городе его мало.
            if (metersBetween(from, at) < maxOf(MIN_SHIFT_M, accuracyM.toDouble())) return
            shown = bearing(from, at)
            trust(shown, at, timeMs)
        }
    }

    private fun trust(course: Float, at: LatLng, timeMs: Long) {
        sure = course
        sureAt = timeMs
        anchor = at
    }

    /** Курс, по которому можно строить дорогу; null — неизвестен. */
    fun course(nowMs: Long): Int? =
        sure?.takeIf { nowMs - sureAt <= KEEP_MS }?.let { it.roundToInt() % 360 }

    /** Курс только что подтверждён движением. */
    fun moving(nowMs: Long): Boolean = sure != null && nowMs - sureAt <= 2_000L
}

/** На сколько повернуть от [from] к [to] коротким путём: из 350° в 10° — это +20. */
fun turn(from: Float, to: Float): Float = ((to - from) % 360f + 540f) % 360f - 180f
