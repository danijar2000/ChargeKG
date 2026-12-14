package com.chargekg.app.domain

/**
 * Ниже этой скорости (м/с) курсу спутников верить нельзя: у стоящей машины он
 * случайный, и она крутилась бы на светофоре.
 */
private const val MIN_SPEED = 1.5f

/** Сдвиг, по которому курс считается сам, если телефон его не сообщил. */
private const val MIN_SHIFT_M = 15f

/**
 * Куда повернуть машину: новый курс, если человек едет, иначе прежний.
 *
 * @param reported курс от телефона или null
 * @param shiftM сколько метров от прошлой точки
 * @param course направление от прошлой точки к новой
 */
fun heading(previous: Float, reported: Float?, speed: Float, shiftM: Float, course: Float): Float = when {
    reported != null && speed >= MIN_SPEED -> reported
    reported == null && shiftM >= MIN_SHIFT_M -> (course + 360f) % 360f
    else -> previous
}

/** На сколько повернуть от [from] к [to] коротким путём: из 350° в 10° — это +20. */
fun turn(from: Float, to: Float): Float = ((to - from) % 360f + 540f) % 360f - 180f
