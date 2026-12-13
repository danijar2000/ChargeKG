package com.chargekg.app

import com.chargekg.app.data.Station
import com.chargekg.app.domain.GROUP_DIAMETER_M
import com.chargekg.app.domain.GROUP_MAX
import com.chargekg.app.domain.distanceM
import com.chargekg.app.domain.groupNearby
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupingTest {
    /** Станция в стольких-то метрах к северу от начала. */
    private fun at(id: String, meters: Double) = Station(
        id = id, network = null, name = "", address = "", lat = 42.87 + meters / 111_320, lng = 74.6,
        promotions = emptyList(), free = 1, busy = 0, offline = 0, total = 1, statusStale = false,
        connectors = emptyList(), mergedCount = 1, merged = emptyList(),
    )

    private fun ids(stations: List<Station>) = groupNearby(stations).map { c -> c.stations.map { it.id }.toSet() }

    @Test
    fun `в одну метку сводятся только станции в пределах ста метров`() {
        assertEquals(listOf(setOf("a", "b"), setOf("c")), ids(listOf(at("a", 0.0), at("b", 99.0), at("c", 250.0))))
        assertEquals(2, groupNearby(listOf(at("a", 0.0), at("b", 101.0))).size)
    }

    @Test
    fun `цепочка соседей не растягивает группу вдоль улицы`() {
        val street = (0..20).map { at("s%02d".format(it), it * 60.0) }
        for (group in groupNearby(street)) {
            for (a in group.stations) for (b in group.stations) {
                assertTrue(distanceM(a, b) <= GROUP_DIAMETER_M)
            }
        }
    }

    @Test
    fun `больше восемнадцати станций в группу не попадает и ни одна не теряется`() {
        val crowd = (0 until 40).map { at("s%02d".format(it), it * 1.0) }
        val groups = groupNearby(crowd)
        assertEquals(listOf(18, 18, 4), groups.map { it.stations.size }.sortedDescending())
        assertEquals(GROUP_MAX, groups.maxOf { it.stations.size })
        assertEquals(crowd.map { it.id }.toSet(), groups.flatMap { it.stations }.map { it.id }.toSet())
    }

    @Test
    fun `состав групп не зависит от порядка выдачи`() {
        val list = (0 until 30).map { at("s%02d".format(it), it * 37.0) }
        assertEquals(ids(list).toSet(), ids(list.shuffled()).toSet())
    }
}
