package com.chargekg.app.domain

import com.chargekg.app.data.Station
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Станции, показываемые на карте одной меткой.
 *
 * Это ЭКРАННАЯ группировка, она никак не связана со склейкой на сервере
 * (`merged_count`): там объединяются станции одной сети, стоящие в пределах
 * 15 метров, и такая точка приходит уже единой. Здесь — соседи по площадке, в
 * том числе из разных сетей.
 */
data class Cluster(
    val stations: List<Station>,
    val lat: Double,
    val lng: Double,
) {
    val single: Station? get() = stations.singleOrNull()

    /**
     * Идентификатор берётся наименьшим среди входящих: он не должен зависеть
     * от порядка выборки, иначе метка «прыгала» бы между перерисовками.
     */
    val id: String get() = stations.minOf { it.id }

    val totalPorts: Int get() = stations.sumOf { it.total }

    /** Занятость неизвестна, если её нет хотя бы у одной станции группы. */
    val unknownBusy: Boolean get() = stations.any { it.unknownBusy }

    val free: Int get() = stations.sumOf { it.free ?: 0 }
    val busy: Int get() = stations.sumOf { it.busy ?: 0 }
}

/**
 * С этого зума группы распадаются на отдельные станции. Сто метров на нём —
 * около 230 точек экрана: соседние метки уже можно нажать по отдельности.
 */
const val SPLIT_ZOOM = 18.0

/** Группа помещается в круг такого поперечника. */
const val GROUP_DIAMETER_M = 100.0

/** Больше станций в одну метку не сводим: за числом было бы не видно места. */
const val GROUP_MAX = 18

/**
 * Сводит в одну метку только станции, которые действительно стоят рядом: между
 * любыми двумя в группе не больше [GROUP_DIAMETER_M]. От зума состав не
 * зависит — далёкие друг от друга станции не объединяются никогда.
 *
 * Условие проверяется для каждой пары, а не до первой станции: иначе цепочка
 * «рядом с соседом» растянула бы группу вдоль целой улицы.
 */
fun groupNearby(stations: List<Station>): List<Cluster> {
    // Порядок по идентификатору: от порядка выдачи состав групп не зависит.
    val ordered = stations.sortedBy { it.id }
    val taken = BooleanArray(ordered.size)
    val out = ArrayList<Cluster>(ordered.size)
    for (i in ordered.indices) {
        if (taken[i]) continue
        taken[i] = true
        val group = arrayListOf(ordered[i])
        val near = (i + 1 until ordered.size)
            .filter { !taken[it] }
            .map { it to distanceM(ordered[i], ordered[it]) }
            .filter { it.second <= GROUP_DIAMETER_M }
            .sortedBy { it.second }
        for ((j, _) in near) {
            if (group.size == GROUP_MAX) break
            if (group.all { distanceM(it, ordered[j]) <= GROUP_DIAMETER_M }) {
                group += ordered[j]
                taken[j] = true
            }
        }
        out += Cluster(
            stations = group,
            lat = group.sumOf { it.lat } / group.size,
            lng = group.sumOf { it.lng } / group.size,
        )
    }
    return out
}

fun separate(stations: List<Station>): List<Cluster> =
    stations.map { Cluster(listOf(it), it.lat, it.lng) }

/** Метры по прямой. На сотне метров плоская формула точнее самих координат. */
fun distanceM(a: Station, b: Station): Double {
    val metersPerDegree = 111_320.0
    val dLat = (a.lat - b.lat) * metersPerDegree
    val dLng = (a.lng - b.lng) * metersPerDegree * cos(Math.toRadians(a.lat))
    return hypot(dLat, dLng)
}
