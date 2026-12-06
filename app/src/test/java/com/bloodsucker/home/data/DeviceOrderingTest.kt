package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import org.junit.Assert.*
import org.junit.Test

class DeviceOrderingTest {
    private fun device(key: String, time: Long = 0, name: String = key) = SmartDevice(key, DeviceKind.SENSOR, name, lastSeen = time)
    @Test fun telemetryAndAliasesDoNotReorderDefaultList() {
        assertEquals(listOf("a", "b"), DeviceOrdering.sort(listOf(device("b", 99, "AAA"), device("a", 1, "ZZZ")), emptyList()).map { it.key })
    }
    @Test fun customOrderSurvivesMissingDevicesAndReplay() {
        val visible = listOf(device("a"), device("b"), device("c"))
        val saved = listOf("a", "missing", "b", "c")
        val moved = DeviceOrdering.move(visible, saved, "b", -1)
        assertEquals(listOf("b", "missing", "a", "c"), moved)
        assertEquals(moved, DeviceOrdering.decode(DeviceOrdering.encode(moved)))
        val replay = listOf(device("d"), device("a"), device("c"), device("b"), device("missing"))
        assertEquals(listOf("b", "missing", "a", "c", "d"), DeviceOrdering.sort(replay, moved).map { it.key })
    }
    @Test fun boundaryMovesDoNothing() {
        val visible = listOf(device("a"), device("b"))
        assertTrue(DeviceOrdering.move(visible, emptyList(), "a", -1).isEmpty())
        assertTrue(DeviceOrdering.move(visible, emptyList(), "b", 1).isEmpty())
        assertTrue(DeviceOrdering.move(visible, emptyList(), "unknown", 1).isEmpty())
    }
}
