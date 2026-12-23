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

    private fun partyLight(prefix: String = "spoo"): SmartDevice =
        SmartDevice("spooboola:$prefix", DeviceKind.SPOOBOOLA, "Spooboola",
            stateTopic = "$prefix/state", explicitAvailability = true,
            readings = listOf(Reading("Available mask", "4194303"), Reading("Mode", "Manual")) +
                (0 until 22).map { Reading("Channel $it", if (it == 13) "800" else if (it == 12) "400" else "0") })

    @Test fun partyLightIsPresentedAsIndependentFixturesNotRawDevice() {
        val device = partyLight()
        val groups = DashboardModel.groups(listOf(device), DashboardPreferences())
        assertEquals(listOf("Wash", "Derby", "BeeEye", "Water", "Lasers"), groups.map { it.name })
        assertEquals(5, groups.map { it.key }.distinct().size)
        assertTrue(groups.all { it.primary.key == device.key && it.lights })
        assertTrue(groups.all { it.readings.isEmpty() && DashboardModel.quickChoices(it).isEmpty() })
        assertTrue(DashboardModel.search(groups.first(), "spooboola wash"))
        assertFalse(DashboardModel.search(groups.first(), "motor"))
        assertTrue(DashboardModel.search(groups[3], "water white"))
        val water = groups[3]
        val customized = DashboardModel.groups(listOf(device), DashboardPreferences(
            order = listOf(water.key), names = mapOf(water.key to "Ceiling water"), hidden = setOf(water.key)))
        assertEquals("Ceiling water", customized.first().name)
        assertTrue(customized.first().hidden)
        assertFalse(customized.drop(1).any { it.hidden })
        val multiple = DashboardModel.groups(listOf(device, partyLight("spoo-other")), DashboardPreferences())
        assertEquals(10, multiple.map { it.key }.distinct().size)
    }

    @Test fun partyFixtureBrightnessAndColorUseOnlyTheirOwnChannels() {
        val device = partyLight()
        assertEquals(80, SpooboolaFixture.WASH.brightness(device))
        assertEquals(RgbColor(204, 102, 0), SpooboolaFixture.WASH.color(device))
        assertEquals(mapOf(14 to 500, 13 to 250, 12 to 0),
            SpooboolaFixture.WASH.brightnessDuties(RgbColor(204, 102, 0), 50))
        assertEquals(mapOf(14 to 0, 13 to 0, 12 to 0),
            SpooboolaFixture.WASH.brightnessDuties(RgbColor(204, 102, 0), 0))
        assertEquals(mapOf(9 to 1000, 11 to 0, 8 to 0),
            SpooboolaFixture.WATER.rgbDuties(RgbColor(255, 0, 0)))
        assertEquals(10, SpooboolaFixture.WATER.whiteChannel)
        assertEquals(1, SpooboolaFixture.WATER.motorChannel)
        assertEquals(listOf(17, 18, 19), SpooboolaFixture.LASERS.monochrome.map { it.second })
        val channels = SpooboolaFixture.entries.flatMap {
            it.rgbChannels + listOfNotNull(it.whiteChannel, it.motorChannel) + it.monochrome.map { pair -> pair.second }
        }
        assertEquals((1..22).filterNot { it in listOf(6, 7) }, channels.sorted())
        assertTrue(Spooboola.available(device, 14))
        assertFalse(Spooboola.available(device.copy(readings = listOf(Reading("Available mask", "0"))), 14))
    }
}
