package com.chargekg.app.domain

import kotlin.math.roundToInt

/** Заряд машины и всё, что нужно, чтобы перевести его в километры. */
data class Battery(val percent: Double, val capacityKwh: Double, val per100: Double) {
    val rangeKm: Int get() = (percent / 100 * capacityKwh / per100 * 100).roundToInt()
}

enum class Reach {
    OK,

    /** Доедет, но почти пустым. */
    LOW,

    /** По расчёту доедет, но ветер, холод или объезд съедят остаток. */
    RISK,
    NO,
}

/** Что останется в батарее у станции. [needPercent] — сколько съест дорога. */
data class Arrival(val percent: Int, val needPercent: Double, val shortKm: Int, val reach: Reach)

/** Дорога длиннее прямой примерно во столько: пока маршрута нет, считаем так. */
const val ROAD_FACTOR = 1.3

/** Настолько настоящий расход может оказаться выше среднего. */
private const val SPARE = 1.15

private const val LOW_PERCENT = 10.0
private const val RISK_PERCENT = 3.0

fun Battery.arrival(roadM: Double): Arrival {
    val need = roadM / 1000 * per100 / capacityKwh
    val left = percent - need
    val worst = percent - need * SPARE
    val reach = when {
        left <= 0 -> Reach.NO
        worst < RISK_PERCENT -> Reach.RISK
        worst < LOW_PERCENT -> Reach.LOW
        else -> Reach.OK
    }
    val short = if (left < 0) (-left / 100 * capacityKwh / per100 * 100).roundToInt().coerceAtLeast(1) else 0
    return Arrival(left.roundToInt().coerceAtLeast(0), need, short, reach)
}

/** Правдоподобный расход, кВт·ч на 100 км: всё за пределами — сбой счётчика. */
val SANE_PER_100 = 8.0..45.0

/** Правдоподобная ёмкость батареи легкового электромобиля, кВт·ч. */
val SANE_CAPACITY = 10.0..200.0

/** Показания счётчиков машины: пробег и сколько энергии ушло за всё время. */
data class Odometer(val km: Double, val kwh: Double)

/** Расход считается по последним стольким километрам… */
private const val WINDOW_KM = 60.0

/** …и только когда их набралось достаточно. */
private const val MIN_WINDOW_KM = 10.0
private const val STEP_KM = 2.0

/** Добавить показания; старое, лишнее и сбойное выбрасывается. */
fun List<Odometer>.plusReading(next: Odometer): List<Odometer> {
    val last = lastOrNull() ?: return listOf(next)
    val km = next.km - last.km
    // Счётчики только растут, а сотню километров между опросами не проехать,
    // разве что приложение долго не открывали: тогда окно начинается заново.
    if (km < 0 || next.kwh < last.kwh || km > WINDOW_KM) return listOf(next)
    if (km < STEP_KM) return this
    return (this + next).dropWhile { next.km - it.km > WINDOW_KM }
}

/** Свежий расход по окну, а пока оно короткое — средний за всю жизнь машины. */
fun averagePer100(window: List<Odometer>, now: Odometer): Double? {
    val first = window.firstOrNull()
    if (first != null && now.km - first.km >= MIN_WINDOW_KM) {
        val recent = (now.kwh - first.kwh) / (now.km - first.km) * 100
        if (recent in SANE_PER_100) return recent
    }
    return (now.kwh / now.km * 100).takeIf { it in SANE_PER_100 }
}
