package com.bloodsucker.home.data

import com.bloodsucker.home.model.ProjectorMode
import com.bloodsucker.home.model.RgbColor
import org.junit.Assert.*
import org.junit.Test

class ProjectorH801Test {
    @Test fun lightStateParsesOnlyDocumentedFieldsAndPreservesPartials() {
        val rgb = ProjectorH801.parseTopic(
            ProjectorH801.RGB_STATE_TOPIC,
            """{"state":"ON","brightness":128,"color":{"r":10,"g":20,"b":30},"gamma":2.2}"""
        )!!.values!!
        assertEquals(true, rgb.rgb!!.power)
        assertEquals(128, rgb.rgb.brightness)
        assertEquals(RgbColor(10, 20, 30), rgb.rgb.color)

        val partial = ProjectorH801.parseTopic(ProjectorH801.RGB_STATE_TOPIC, """{"brightness":0}""")!!.values!!
        assertNull(partial.rgb!!.power)
        assertEquals(0, partial.rgb.brightness)
        assertNull(partial.rgb.color)

        val plain = ProjectorH801.parseTopic(ProjectorH801.WHITE_STATE_TOPIC, "OFF")!!.values!!
        assertEquals(false, plain.white!!.power)

        listOf(
            """{"brightness":256}""",
            """{"brightness":"200"}""",
            """{"brightness":12.5}""",
            """{"color":{"r":255,"g":0}}""",
            """{"color":{"r":255,"g":0,"b":300}}""",
            """{"state":"BOGUS"}""",
            "{not json"
        ).forEach { payload ->
            assertNull(payload, ProjectorH801.parseTopic(ProjectorH801.RGB_STATE_TOPIC, payload)!!.values)
        }
    }

    @Test fun motorSpeedZeroMeansOffAndSpeedAcceptsPlainOrJson() {
        val zero = ProjectorH801.parseTopic(ProjectorH801.MOTOR_SPEED_STATE_TOPIC, "0")!!.values!!
        assertEquals(0, zero.motorSpeed)
        assertEquals(false, zero.motorPower)

        val plain = ProjectorH801.parseTopic(ProjectorH801.MOTOR_SPEED_STATE_TOPIC, "73")!!.values!!
        assertEquals(73, plain.motorSpeed)
        assertNull(plain.motorPower)

        val json = ProjectorH801.parseTopic(ProjectorH801.MOTOR_SPEED_STATE_TOPIC, """{"speed_level":100}""")!!.values!!
        assertEquals(100, json.motorSpeed)

        listOf("101", "-1", """{"speed_level":"50"}""", """{"speed_level":12.5}""", "fast")
            .forEach { payload -> assertNull(payload, ProjectorH801.parseTopic(ProjectorH801.MOTOR_SPEED_STATE_TOPIC, payload)!!.values) }

        val power = ProjectorH801.parseTopic(ProjectorH801.MOTOR_STATE_TOPIC, """{"state":"ON"}""")!!.values!!
        assertEquals(true, power.motorPower)
    }

    @Test fun modeAvailabilityAndCommandTopicsAreStrictlyRecognized() {
        assertEquals(ProjectorMode.MANUAL, ProjectorH801.parseTopic(ProjectorH801.MODE_STATE_TOPIC, "Manual")!!.values!!.mode)
        assertEquals(ProjectorMode.STREAMING, ProjectorH801.parseTopic(ProjectorH801.MODE_STATE_TOPIC, " streaming ")!!.values!!.mode)
        assertNull(ProjectorH801.parseTopic(ProjectorH801.MODE_STATE_TOPIC, "Auto")!!.values)

        assertEquals(true, ProjectorH801.parseTopic(ProjectorH801.STATUS_TOPIC, "online")!!.values!!.availability)
        assertEquals(false, ProjectorH801.parseTopic(ProjectorH801.STATUS_TOPIC, "offline")!!.values!!.availability)
        assertNull(ProjectorH801.parseTopic(ProjectorH801.STATUS_TOPIC, "ready")!!.values)

        ProjectorH801.commandTopics.forEach { topic ->
            val result = ProjectorH801.parseTopic(topic, """{"state":"ON"}""")
            assertNotNull(topic, result)
            assertNull(topic, result!!.values)
        }
        assertNull(ProjectorH801.parseTopic("projector-h801/light/unknown/state", "ON"))
        assertEquals(ProjectorMode.MANUAL, ProjectorMode.entries.first { it.wireValue == "Manual" })
    }

    @Test fun commandsAreMinimalValidatedJsonWithNoGamma() {
        assertEquals("""{"state":"ON"}""", ProjectorH801.rgbPowerCommand(true))
        assertEquals("""{"state":"OFF"}""", ProjectorH801.rgbPowerCommand(false))
        assertEquals("""{"state":"ON","brightness":0}""", ProjectorH801.rgbBrightnessCommand(0))
        assertEquals("""{"state":"ON","brightness":255}""", ProjectorH801.rgbBrightnessCommand(255))
        assertNull(ProjectorH801.rgbBrightnessCommand(256))
        assertEquals("""{"state":"ON","color":{"r":1,"g":2,"b":3}}""", ProjectorH801.rgbColorCommand(1, 2, 3))
        assertNull(ProjectorH801.rgbColorCommand(-1, 2, 3))
        assertEquals("""{"state":"OFF"}""", ProjectorH801.whitePowerCommand(false))
        assertEquals("""{"state":"ON","brightness":128}""", ProjectorH801.whiteBrightnessCommand(128))
        assertEquals("ON", ProjectorH801.motorPowerCommand(true))
        assertEquals("OFF", ProjectorH801.motorPowerCommand(false))
        assertEquals("""{"state":"OFF","transition":0}""", ProjectorH801.allOffLightCommand())
        assertEquals("1", ProjectorH801.motorSpeedCommand(1))
        assertEquals("100", ProjectorH801.motorSpeedCommand(100))
        assertNull(ProjectorH801.motorSpeedCommand(0))
        assertNull(ProjectorH801.motorSpeedCommand(101))
        assertEquals("Manual", ProjectorH801.modeCommand(ProjectorMode.MANUAL))
        assertEquals("Streaming", ProjectorH801.modeCommand(ProjectorMode.STREAMING))
        assertEquals("This app / native ESPHome (Manual)", ProjectorH801.owner(ProjectorMode.MANUAL))
        assertTrue(ProjectorH801.owner(ProjectorMode.MANUAL).contains("native ESPHome"))
        assertEquals("LedFx / E1.31 stream", ProjectorH801.owner(ProjectorMode.STREAMING))
        assertEquals("Not reported", ProjectorH801.owner(null))
    }
}
