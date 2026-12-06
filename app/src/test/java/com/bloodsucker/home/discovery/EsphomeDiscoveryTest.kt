package com.bloodsucker.home.discovery

import com.bloodsucker.home.data.EsphomeDiscovery
import com.bloodsucker.home.model.DeviceKind
import org.junit.Assert.*
import org.junit.Test

class EsphomeDiscoveryTest {
    private fun parse(topic: String, payload: String) = TopicDiscovery.parse(topic, payload.toByteArray(), 100L)
    @Test fun airLightAndSensorsShareIdentity() {
        val light = parse("air-purifier/light/state", """{"state":"ON","brightness":123,"color":{"r":1,"g":2,"b":3},"effect":"E1.31"}""").device!!
        val sensor = parse("air-purifier/sensor/bme680_temperature/state", "20").device!!
        assertEquals(EsphomeDiscovery.KEY, light.key)
        assertEquals(light.key, sensor.key)
        assertEquals("#010203", light.color)
        assertEquals("E1.31", light.effect)
        assertEquals("68.0°F", sensor.readings.single().value)
        assertFalse(light.online)
        assertTrue(parse("air-purifier/status", "online").device!!.online)
        assertEquals(true, parse("air-purifier/ledfx/state", "ON").device!!.liveMode)
        assertNull(parse("air-purifier/light/command", """{"state":"OFF"}""").device)
    }
    @Test fun conventionalTelemetryGroupsByNodeAndCommandsAreNotState() {
        val a = parse("blacklight/sensor/wifi_rssi/state", "-42").device!!
        val b = parse("blacklight/text_sensor/ip_address/state", "192.168.88.81").device!!
        assertEquals(a.key, b.key)
        assertEquals(DeviceKind.SENSOR, a.kind)
        assertNull(parse("blacklight/switch/relay/command", "ON").device)
        assertNull(parse("blacklight/sensor/temperature/state", "NaN").device)
    }
}
