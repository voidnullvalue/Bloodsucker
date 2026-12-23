package com.bloodsucker.home.data

import com.bloodsucker.home.discovery.TopicDiscovery
import com.bloodsucker.home.model.DeviceKind
import org.junit.Assert.*
import org.junit.Test

class SpooboolaTest {
    private val snapshot = """{
        "online":true,"channel_count":4,"available_mask":15,"active_mask":3,
        "duty":[1000,500,0,0],
        "effect":{"active":false,"type":0,"mask":0,"level":0,"period_ms":1000},
        "effects":{"running":true,"mode":1,"effect":25,"brightness":800,"speed":600,"fixture_mask":15},
        "audio":{"enabled":false,"available":true},
        "firmware":"1.2"
    }""".trimIndent()

    @Test fun retainedStateDiscoversFixture() {
        val result = TopicDiscovery.parse("spoo/state", snapshot.toByteArray(), 1234L)
        assertTrue(result.recognized)
        val device = result.device!!
        assertEquals(DeviceKind.SPOOBOOLA, device.kind)
        assertEquals("spooboola:spoo", device.key)
        assertEquals(800, device.level)
        assertEquals("Fire", device.effect)
        assertEquals("Autonomous", device.detail)
        assertEquals("1000", device.readings.first { it.label == "Channel 0" }.value)
    }

    @Test fun availabilityIsExplicit() {
        val result = TopicDiscovery.parse("spoo/availability", "offline".toByteArray())
        assertTrue(result.recognized)
        assertFalse(result.device!!.online)
        assertTrue(result.device!!.explicitAvailability)
    }

    @Test fun arbitraryStateAndCommandsDoNotMasqueradeAsFixture() {
        assertFalse(TopicDiscovery.parse("weather/state", """{"online":true}""".toByteArray()).recognized)
        assertFalse(TopicDiscovery.parse("spoo/channel/0/set", "1000".toByteArray()).recognized)
        assertNull(Spooboola.parse("spoo/state", snapshot.replace("\"brightness\":800", "\"brightness\":10001"), 1L))
    }

    @Test fun commandsMatchFirmwareTopicsAndBounds() {
        val device = Spooboola.parse("spoo/state", snapshot, 1L)!!.device
        assertEquals("spoo/all_off" to "off", Spooboola.command(device, "all_off"))
        assertEquals("spoo/effects/set" to "mode=2", Spooboola.command(device, "mode", 2))
        assertEquals("spoo/effects/set" to "effect=25", Spooboola.command(device, "effect", 25))
        assertEquals("spoo/effects/set" to "brightness=800", Spooboola.command(device, "brightness", 800))
        assertEquals("spoo/preset/set" to "7", Spooboola.command(device, "preset", 7))
        assertEquals("spoo/channel/2/set" to "500", Spooboola.command(device, "channel/2", 500))
        assertEquals("spoo/group/3/set" to "1000", Spooboola.command(device, "group/3", 1000))
        assertNull(Spooboola.command(device, "channel/32", 100))
        assertNull(Spooboola.command(device, "preset", 8))
        assertNull(Spooboola.command(device, "speed", -1))
        assertNull(Spooboola.command(device, "audio/set", 100))
    }
}
