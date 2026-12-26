package com.chargekg.app.domain

/** Участок пути: сколько проехали и сколько процентов батареи это стоило. */
data class Leg(val km: Double, val percent: Double)

/** Показание машины в момент [timeMs]. */
data class Mark(val km: Double, val percent: Double, val timeMs: Long)

/** Участок закрывается, когда набралось столько: на коротком мешает округление. */
private const val LEG_KM = 10.0
private const val MIN_OPEN_KM = 5.0
private const val KEEP_LEGS = 100

/** Через столько километров участок значит вдвое меньше. */
private const val HALF_KM = 30.0

/** Среднее за всю жизнь машины весит как столько километров. */
private const val PRIOR_KM = 5.0

/** Реже между показаниями — приложение закрывали. */
private const val GAP_MS = 5 * 60_000L

/** За перерыв ехали хотя бы так, км/ч, — значит, не стояли и не заряжались. */
private const val GAP_KMH = 20.0

/** Стоим, а заряд вырос на столько — это зарядка. */
private const val CHARGED = 1.0

/**
 * Статистика расхода по самой батарее: сколько процентов ушло на пройденный
 * путь. В ней есть всё, что тратит машина в дороге: печка, скорость, подъёмы.
 * Стоянки и зарядки не считаются.
 */
data class Usage(
    /** Законченные участки, новые в конце. */
    val legs: List<Leg> = emptyList(),
    /** Начало текущего участка. */
    val start: Mark? = null,
    /** Последнее показание, после которого машина сдвинулась. */
    val last: Mark? = null,
) {
    /** По скольким километрам собрана. */
    val km: Double get() = legs.sumOf { it.km } + (open()?.km ?: 0.0)

    operator fun plus(now: Mark): Usage {
        val from = start ?: return restart(now)
        val prev = last ?: from
        val km = now.km - prev.km
        val gapMs = now.timeMs - prev.timeMs
        if (km < 0 || gapMs < 0) return restart(now)
        if (km < 1) {
            // Стоим: заряжаемся либо печка греет на месте — к дороге не относится.
            return if (now.percent >= prev.percent + CHARGED || gapMs > GAP_MS) closed(prev).restart(now) else this
        }
        if (gapMs > GAP_MS && km / (gapMs / 3_600_000.0) < GAP_KMH) return closed(prev).restart(now)
        val next = copy(last = now)
        return if (now.km - from.km >= LEG_KM) next.closed(now).copy(start = now, last = now) else next
    }

    /**
     * Расход, кВт·ч на 100 км, при ёмкости [capacityKwh]. Свежие километры
     * важнее: сегодняшний мороз и печка нужны сейчас, а не в среднем за год.
     */
    fun per100(capacityKwh: Double, usual: Double): Double {
        var weightKm = PRIOR_KM
        var percent = PRIOR_KM * usual / capacityKwh
        var behind = 0.0
        for (leg in listOfNotNull(open()) + legs.asReversed()) {
            val weight = Math.pow(0.5, behind / HALF_KM)
            weightKm += leg.km * weight
            percent += leg.percent * weight
            behind += leg.km
        }
        return (percent * capacityKwh / weightKm).coerceIn(SANE_PER_100)
    }

    private fun restart(now: Mark) = copy(start = now, last = now)

    private fun leg(to: Mark): Leg? = start?.let { Leg(to.km - it.km, it.percent - to.percent) }

    private fun open(): Leg? = last?.let(::leg)?.takeIf { it.km >= MIN_OPEN_KM }

    private fun closed(to: Mark): Usage {
        val leg = leg(to)?.takeIf { it.km >= MIN_OPEN_KM } ?: return this
        return copy(legs = (legs + leg).takeLast(KEEP_LEGS))
    }

    /** Строка для настроек телефона. */
    fun encode(): String = buildList {
        for (m in listOf(start, last)) add(if (m == null) "" else "${m.km},${m.percent},${m.timeMs}")
        for (l in legs) add("${l.km},${l.percent}")
    }.joinToString(";")

    companion object {
        fun decode(text: String): Usage {
            val parts = text.split(';')
            fun mark(i: Int) = parts.getOrNull(i)?.takeIf { it.isNotEmpty() }?.split(',')?.let {
                Mark(it[0].toDouble(), it[1].toDouble(), it[2].toLong())
            }
            return Usage(
                parts.drop(2).map { val (km, percent) = it.split(','); Leg(km.toDouble(), percent.toDouble()) },
                mark(0), mark(1),
            )
        }
    }
}
