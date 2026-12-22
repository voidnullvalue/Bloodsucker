package com.bloodsucker.home.data

import org.junit.Assert.*
import org.junit.Test

class GatewayControlsTest {
    @Test fun parsesEsphomeSwitchLightAndNumberControls() {
        val controls = GatewayControls.parse("""[
          {"topic":"clock/switch/live/state","writable":true,"control":"switch","value":"ON","last_seen":1},
          {"topic":"clock/light/status/state","writable":true,"control":"light","value":"{\"state\":\"ON\",\"brightness\":122}","last_seen":2},
          {"topic":"clock/number/gain/state","writable":true,"control":"number","value":"4.5","last_seen":3}
        ]""")
        assertEquals(3, controls.size)
        assertTrue(controls.first { it.controlType == "switch" }.power == true)
        assertEquals(122, controls.first { it.controlType == "light" }.level)
        assertEquals(4.5, controls.first { it.controlType == "number" }.numericValue!!, 0.0)
    }

    @Test fun publishesDeviceControlsBeforeAnySlowMetadataRequest() {
        val raw = """[
          {"topic":"clock/status","value":"offline"},
          {"topic":"clock/light/status/state","writable":true,"control":"light","value":"ON"},
          {"topic":"wled/abcdef/status","name":"Kitchen","writable":true,"control":"wled","value":"online"},
          {"topic":"geo-lamp/light/state","writable":true,"control":"light","value":"ON"}
        ]"""
        var initial: List<com.bloodsucker.home.model.SmartDevice>? = null
        val calls = mutableListOf<String>()
        val result = GatewayControls.enrich(raw, metadata = { node ->
            assertNotNull("The topic snapshot must already be published", initial)
            calls += node
            GatewayControls.Catalog(listOf("Rainbow"), listOf("Restart"))
        }, onInitial = { devices -> initial = devices })

        val early = initial!!
        assertEquals(setOf("control:clock/light/status/state", "wled:ABCDEF"), early.map { it.key }.toSet())
        val clock = early.first { it.controlType == "light" }
        assertFalse(clock.online)
        assertTrue(clock.controlOptions.isEmpty())
        assertTrue(calls.contains("clock"))
        val enriched = result.first { it.key == clock.key }
        assertFalse(enriched.online)
        assertEquals(listOf("Rainbow"), enriched.controlOptions)
        assertTrue(result.any { it.key == "control:clock/button/restart/command" && !it.online })
    }

    @Test fun gatewaySeedsWledLightsWhileExcludingOtherNativeControls() {
        val controls = GatewayControls.parse("""[
          {"topic":"wled/abcdef/status","name":"Kitchen","writable":true,"control":"wled","value":"online","last_seen":4},
          {"topic":"matter/1/1/514/2","writable":true,"control":"percent","value":"0"},
          {"topic":"wol/aabbccddeeff/","writable":true,"control":"trigger","value":"registered"}
        ]""")
        assertEquals(1, controls.size)
        assertEquals("wled:ABCDEF", controls.single().key)
        assertEquals("Kitchen", controls.single().name)
        assertTrue(controls.single().online)
    }
}
