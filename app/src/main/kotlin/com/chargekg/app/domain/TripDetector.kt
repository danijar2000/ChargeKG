package com.chargekg.app.domain

/** С этой скорости (м/с, 18 км/ч) человек едет, а не идёт. */
private const val DRIVE_SPEED = 5f

/** Столько чистого движения нужно, чтобы признать поездку. */
private const val DRIVE_MS = 7_000L

/** Стоянка короче этого — светофор: накопленное движение не сгорает. */
private const val PAUSE_MS = 60_000L

/** После такой стоянки начинается уже другая поездка. */
const val TRIP_END_MS = 180_000L

/** Больше этого один промежуток между точками не добавляет: спутники пропадали. */
private const val MAX_STEP_MS = 3_000L

/** Точнее этого места не знаем — и скорости верить нельзя. */
private const val MAX_ACCURACY_M = 50f

/**
 * Понимает, что человек поехал: несколько секунд движения со скоростью машины.
 * Считается само движение, а не время с его начала, иначе светофор каждый раз
 * возвращал бы отсчёт к нулю.
 */
class TripDetector {
    private var lastAt: Long? = null
    private var lastFastAt: Long? = null
    private var movedMs = 0L
    private var muted = false

    /** Очередная точка; true — человек едет. [speed] null — телефон её не знает. */
    fun onFix(atMs: Long, speed: Float?, accuracyM: Float): Boolean {
        val step = atMs - (lastAt ?: atMs)
        lastAt = atMs
        if (speed != null && speed >= DRIVE_SPEED && accuracyM <= MAX_ACCURACY_M) {
            val idle = idleMs(atMs)
            if (idle > PAUSE_MS) movedMs = 0
            if (idle > TRIP_END_MS) muted = false
            movedMs += step.coerceIn(0, MAX_STEP_MS)
            lastFastAt = atMs
        }
        return !muted && movedMs >= DRIVE_MS
    }

    /** Сколько машина уже не едет. */
    fun idleMs(atMs: Long): Long = lastFastAt?.let { atMs - it } ?: 0L

    /** Отсчёт заново: человек занят картой или выбрал станцию. */
    fun restart() {
        movedMs = 0
    }

    /** Поездку закончили — до следующей стоянки сами её не начинаем. */
    fun mute() {
        restart()
        muted = true
    }

    fun unmute() {
        restart()
        muted = false
    }
}
