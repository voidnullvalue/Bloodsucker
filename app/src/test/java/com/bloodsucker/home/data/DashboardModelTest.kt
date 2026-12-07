package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import org.junit.Assert.*
import org.junit.Test

class DashboardModelTest {
    private val sensor = SmartDevice("esphome-telemetry:filament-lamp", DeviceKind.SENSOR, "Filament Lamp",
        readings = listOf(Reading("Wi-Fi RSSI", "-42 dBm"), Reading("Temperature", "70°F")))
    private val light = SmartDevice("control:filament-lamp/light/filament/state", DeviceKind.CONTROL, "Filament",
        stateTopic = "filament-lamp/light/filament/state", controlType = "light", power = true)
    private val display = SmartDevice("control:filament-lamp/switch/display_power/state", DeviceKind.CONTROL, "Display power",
        stateTopic = "filament-lamp/switch/display_power/state", controlType = "switch", power = false)
    private val govee = SmartDevice("govee:AA", DeviceKind.GOVEE, "Bedroom")
    @Test fun combinesNodeTelemetryAndControlsWithoutChangingCommandIdentity() {
        val groups = DashboardModel.groups(listOf(sensor, light, display, govee), DashboardPreferences())
        assertEquals(2, groups.size)
        val g = groups.first()
        assertEquals("esphome:filament-lamp", g.key)
        assertEquals(light.key, g.powerDevice!!.key)
        assertEquals(listOf(light, display), g.controls)
        assertTrue(g.lights)
        assertTrue(g.climate)
        assertTrue(DashboardModel.search(g, "filament display"))
    }
    @Test fun storesHiddenPinnedAndOrderingAcrossMissingDevices() {
        val p = DashboardPreferences(order = listOf("govee:AA", "absent", "esphome:filament-lamp"),
            hidden = setOf("govee:AA"), pinned = mapOf("esphome:filament-lamp" to true), quick = mapOf("x" to "live"))
        assertEquals(p, DashboardStorage.decode(DashboardStorage.encode(p)))
        val groups = DashboardModel.groups(listOf(light, govee), p)
        assertEquals("govee:AA", groups.first().key)
        assertFalse(DashboardModel.matches(groups.first(), DashboardFilter.ALL))
        assertTrue(DashboardModel.matches(groups.last(), DashboardFilter.PINNED))
        assertEquals(listOf("esphome:filament-lamp", "absent", "govee:AA"), DashboardModel.reorder(p.order, groups.reversed().map { it.key }))
    }
    @Test fun presentationCacheKeepsUnchangedGroupIdentity() {
        val cache = DashboardGroupCache()
        val prefs = DashboardPreferences()
        val devices = listOf(sensor, light, display, govee)
        val initial = cache.groups(devices, prefs)
        assertSame(initial, cache.groups(devices, prefs))
        val next = cache.groups(listOf(sensor.copy(readings = listOf(Reading("Temperature", "71°F"))), light, display, govee), prefs)
        assertNotSame(initial.first(), next.first())
        assertSame(initial.last(), next.last())
        assertEquals("71°F", next.first().readings.single().value)
        val renamed = cache.groups(devices, prefs.copy(names = mapOf("govee:AA" to "Bedroom sensor")))
        assertEquals("Bedroom sensor", renamed.last().name)
    }
    @Test fun diagnosticsAloneAreNotClimate() {
        val g = DashboardModel.groups(listOf(sensor.copy(readings = listOf(Reading("Wi-Fi RSSI", "-42")))), DashboardPreferences()).single()
        assertFalse(g.climate)
        assertTrue(DashboardModel.diagnostic("Wi-Fi RSSI"))
    }
}
