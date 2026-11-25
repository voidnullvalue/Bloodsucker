package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class ProjectorRepositoryTest {
    private class FakePreferences : HomePreferences {
        val strings = mutableMapOf<String, String>()
        val sets = mutableMapOf<String, Set<String>>()
        override fun getString(key: String, defaultValue: String?) = strings[key] ?: defaultValue
        override fun getStringSet(key: String, defaultValue: Set<String>) = sets[key] ?: defaultValue
        override fun putString(key: String, value: String) { strings[key] = value }
        override fun putStringSet(key: String, values: Set<String>) { sets[key] = values.toSet() }
    }

    private data class Published(val topic: String, val payload: String)

    private class FakeTransport : HomeTransport {
        private var onConnection: ((Boolean, String?) -> Unit)? = null
        private var onMessage: ((String, ByteArray, Boolean) -> Unit)? = null
        var connected = false
        var failPublish = false
        val published = mutableListOf<Published>()

        override fun setListener(onConnection: (Boolean, String?) -> Unit, onMessage: (String, ByteArray, Boolean) -> Unit) {
            this.onConnection = onConnection; this.onMessage = onMessage
        }
        override fun connect(uriText: String, clientId: String) { connected = true; onConnection?.invoke(true, null) }
        override fun disconnect() { connected = false; onConnection?.invoke(false, null) }
        override fun publish(topic: String, payload: String): Boolean =
            if (connected && !failPublish) { published += Published(topic, payload); true } else false
        override fun publishWithCompletion(topic: String, payload: String, onComplete: (Boolean) -> Unit): Boolean {
            if (!connected || failPublish) return false
            published += Published(topic, payload)
            onComplete(true)
            return true
        }
        fun emit(topic: String, payload: String, retained: Boolean = false) =
            onMessage?.invoke(topic, payload.toByteArray(), retained)
    }

    private class Harness(
        val coalesceWindowMs: Long = 0,
        val barrierTimeoutMs: Long = 1_000
    ) {
        val prefs = FakePreferences()
        val transport = FakeTransport()
        var gatewayDevices: List<SmartDevice> = emptyList()
        val repo = HomeRepository(
            prefs,
            { transport },
            { gatewayDevices },
            { WledMetadata() },
            autoStart = false,
            clock = { System.currentTimeMillis() },
            projectorDispatcher = Dispatchers.Unconfined,
            projectorCoalesceWindowMs = coalesceWindowMs,
            projectorBarrierTimeoutMs = barrierTimeoutMs,
            projectorPublishTimeoutMs = 500
        )

        init { repo.connect() }

        val projector: SmartDevice get() = repo.state.value.devices.first { it.key == ProjectorH801.KEY }
        val state: ProjectorState get() = projector.projector!!
        fun emit(topic: String, payload: String, retained: Boolean = false) = transport.emit(topic, payload, retained)
        fun lastPublish(): Published = transport.published.last()
        fun online() {
            emit(ProjectorH801.STATUS_TOPIC, "online")
            emit(ProjectorH801.MODE_STATE_TOPIC, "Manual")
            emit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"ON","brightness":128,"color":{"r":10,"g":20,"b":30}}""")
            emit(ProjectorH801.WHITE_STATE_TOPIC, """{"state":"OFF","brightness":64}""")
            emit(ProjectorH801.MOTOR_STATE_TOPIC, """{"state":"ON"}""")
            emit(ProjectorH801.MOTOR_SPEED_STATE_TOPIC, "55")
        }
        fun await(timeoutMs: Long = 2_000, condition: () -> Boolean) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            while (System.nanoTime() < deadline) {
                if (condition()) return
                Thread.sleep(5)
            }
            assertTrue("condition not met within ${timeoutMs}ms", condition())
        }
    }

    @Test fun reportsIndependentChannelsAndStrictPartials() {
        val h = Harness()
        h.online()

        val p = h.projector
        val reported = p.projector!!
        assertEquals(DeviceKind.PROJECTOR, p.kind)
        assertTrue(p.online)
        assertEquals(ProjectorMode.MANUAL, reported.mode)
        assertEquals(true, reported.rgb.power)
        assertEquals(128, reported.rgb.brightness)
        assertEquals(RgbColor(10, 20, 30), reported.rgb.color)
        assertEquals(false, reported.white.power)
        assertEquals(64, reported.white.brightness)
        assertEquals(true, reported.motorPower)
        assertEquals(55, reported.motorSpeed)
        assertEquals(1, h.repo.state.value.devices.count { it.key == ProjectorH801.KEY })

        h.emit(ProjectorH801.RGB_STATE_TOPIC, """{"brightness":10}""")
        assertEquals(true, h.state.rgb.power)
        assertEquals(10, h.state.rgb.brightness)
        assertEquals(RgbColor(10, 20, 30), h.state.rgb.color)

        h.emit(ProjectorH801.WHITE_STATE_TOPIC, """{"brightness":"200"}""")
        h.emit(ProjectorH801.WHITE_STATE_TOPIC, """{"brightness":256}""")
        h.emit(ProjectorH801.RGB_STATE_TOPIC, """{"color":{"r":255,"g":0}}""")
        assertEquals(64, h.state.white.brightness)
        assertEquals(RgbColor(10, 20, 30), h.state.rgb.color)

        h.emit(ProjectorH801.MOTOR_SPEED_STATE_TOPIC, "0")
        assertEquals(0, h.state.motorSpeed)
        assertEquals(false, h.state.motorPower)

        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Streaming")
        assertEquals(ProjectorMode.STREAMING, h.state.mode)
        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Auto")
        h.emit(ProjectorH801.STATUS_TOPIC, "ready")
        assertEquals(ProjectorMode.STREAMING, h.state.mode)
        assertTrue(h.projector.online)
    }

    @Test fun commandsPublishExactPayloadsWithoutOptimisticDeviceState() {
        val h = Harness()
        h.online()
        val before = h.state

        assertTrue(h.repo.setProjectorRgbPower(false))
        assertEquals(ProjectorH801.RGB_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("""{"state":"OFF"}""", h.lastPublish().payload)
        assertTrue(h.repo.setProjectorRgbBrightness(0))
        assertEquals(ProjectorH801.RGB_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("""{"state":"ON","brightness":0}""", h.lastPublish().payload)
        assertTrue(h.repo.setProjectorRgbBrightness(255))
        assertEquals("""{"state":"ON","brightness":255}""", h.lastPublish().payload)
        assertFalse(h.repo.setProjectorRgbBrightness(256))
        assertTrue(h.repo.setProjectorRgbColor(1, 2, 3))
        assertEquals("""{"state":"ON","color":{"r":1,"g":2,"b":3}}""", h.lastPublish().payload)
        assertFalse(h.repo.setProjectorRgbColor(1, 2, 256))

        assertTrue(h.repo.setProjectorWhitePower(true))
        assertEquals(ProjectorH801.WHITE_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("""{"state":"ON"}""", h.lastPublish().payload)
        assertTrue(h.repo.setProjectorWhiteBrightness(128))
        assertEquals("""{"state":"ON","brightness":128}""", h.lastPublish().payload)
        assertFalse(h.repo.setProjectorWhiteBrightness(-1))

        assertTrue(h.repo.setProjectorMotorPower(false))
        assertEquals(ProjectorH801.MOTOR_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("OFF", h.lastPublish().payload)
        assertTrue(h.repo.setProjectorMotorPower(true))
        assertEquals("ON", h.lastPublish().payload)
        assertTrue(h.repo.setProjectorMotorSpeed(1))
        assertEquals(ProjectorH801.MOTOR_SPEED_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("1", h.lastPublish().payload)
        assertTrue(h.repo.setProjectorMotorSpeed(100))
        assertEquals("100", h.lastPublish().payload)
        assertTrue(h.repo.setProjectorMotorSpeed(0))
        assertEquals(ProjectorH801.MOTOR_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("OFF", h.lastPublish().payload)
        assertFalse(h.repo.setProjectorMotorSpeed(101))

        assertTrue(h.repo.setProjectorMode(ProjectorMode.STREAMING))
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("Streaming", h.lastPublish().payload)

        // Commands are not state: the repository keeps the last reported values.
        assertEquals(before, h.state)
        h.emit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"OFF","brightness":1}""")
        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Manual")
        assertEquals(false, h.state.rgb.power)
        assertEquals(1, h.state.rgb.brightness)
        assertEquals(ProjectorMode.MANUAL, h.state.mode)
    }

    @Test fun offlineAndDisconnectRejectCommandsWithNoPublish() {
        val h = Harness()
        h.online()
        h.emit(ProjectorH801.STATUS_TOPIC, "offline")
        val stale = h.projector
        assertFalse(stale.online)

        assertFalse(h.repo.setProjectorRgbPower(false))
        assertFalse(h.repo.setProjectorRgbBrightness(10))
        assertFalse(h.repo.setProjectorRgbColor(1, 2, 3))
        assertFalse(h.repo.setProjectorWhitePower(false))
        assertFalse(h.repo.setProjectorMotorPower(false))
        assertFalse(h.repo.setProjectorMotorSpeed(30))
        assertFalse(h.repo.setProjectorMode(ProjectorMode.MANUAL))
        assertFalse(h.repo.projectorAllOff())
        assertTrue(h.transport.published.none { it.topic in ProjectorH801.topics })

        h.emit(ProjectorH801.STATUS_TOPIC, "online")
        h.transport.disconnect()
        assertFalse(h.repo.setProjectorRgbPower(false))
        assertTrue(h.transport.published.none { it.topic in ProjectorH801.commandTopics })
    }

    @Test fun stateAloneDoesNotAuthorizeCommandsUntilAvailabilityReportsOnline() {
        val h = Harness()
        h.emit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"ON","brightness":128}""")
        assertFalse(h.projector.explicitAvailability)
        assertFalse(h.repo.setProjectorRgbPower(false))
        assertTrue(h.transport.published.isEmpty())

        h.emit(ProjectorH801.STATUS_TOPIC, "offline")
        assertFalse(h.repo.setProjectorRgbPower(false))
        assertTrue(h.transport.published.isEmpty())

        h.emit(ProjectorH801.STATUS_TOPIC, "online")
        // Availability alone is not enough: the mode must be reported too.
        assertFalse(h.repo.setProjectorRgbPower(false))
        assertTrue(h.transport.published.isEmpty())

        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Manual")
        assertTrue(h.repo.setProjectorRgbPower(false))
        assertEquals(ProjectorH801.RGB_COMMAND_TOPIC, h.lastPublish().topic)
    }

    @Test fun normalControlsRequireManualWhileModeAndAllOffStayAvailable() {
        val h = Harness(barrierTimeoutMs = 80)
        h.online()
        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Streaming")
        h.transport.published.clear()

        assertFalse(h.repo.setProjectorRgbPower(false))
        assertFalse(h.repo.setProjectorRgbBrightness(10))
        assertFalse(h.repo.setProjectorRgbColor(1, 2, 3))
        assertFalse(h.repo.setProjectorWhitePower(false))
        assertFalse(h.repo.setProjectorWhiteBrightness(10))
        assertFalse(h.repo.setProjectorMotorPower(false))
        assertFalse(h.repo.setProjectorMotorSpeed(30))
        assertFalse(h.repo.setProjectorMotorSpeed(0))
        assertTrue(h.transport.published.isEmpty())

        // Mode switching and all-off remain reachable while Streaming.
        assertTrue(h.repo.setProjectorMode(ProjectorMode.MANUAL))
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        h.transport.published.clear()
        assertTrue(h.repo.projectorAllOff())
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("Manual", h.lastPublish().payload)
        h.await { !h.repo.state.value.projectorAllOffPending }
        assertTrue(h.transport.published.none { it.topic != ProjectorH801.MODE_COMMAND_TOPIC })
    }

    @Test fun unknownModeDisablesNormalControlsButAllowsManualAndAllOff() {
        val h = Harness(barrierTimeoutMs = 80)
        h.emit(ProjectorH801.STATUS_TOPIC, "online")
        h.transport.published.clear()

        assertFalse(h.repo.setProjectorRgbPower(false))
        assertFalse(h.repo.setProjectorMotorPower(false))
        assertTrue(h.transport.published.isEmpty())

        assertTrue(h.repo.setProjectorMode(ProjectorMode.MANUAL))
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        h.transport.published.clear()
        assertTrue(h.repo.projectorAllOff())
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        h.await { !h.repo.state.value.projectorAllOffPending }
        assertTrue(h.transport.published.none { it.topic != ProjectorH801.MODE_COMMAND_TOPIC })
    }

    @Test fun reconnectRequiresFreshAvailabilityAndModeBeforeNormalCommands() {
        val h = Harness()
        h.online()
        h.transport.disconnect()
        h.repo.connect()
        h.transport.published.clear()

        // Repository state still says Online/Manual, but both are from the old epoch.
        assertFalse(h.repo.setProjectorRgbPower(false))
        assertTrue(h.transport.published.isEmpty())

        h.emit(ProjectorH801.STATUS_TOPIC, "online", retained = true)
        assertFalse(h.repo.setProjectorRgbPower(false))
        assertTrue(h.transport.published.isEmpty())

        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Manual", retained = true)
        assertTrue(h.repo.setProjectorRgbPower(false))
        assertEquals(ProjectorH801.RGB_COMMAND_TOPIC, h.lastPublish().topic)
    }

    @Test fun reconnectAllOffDoesNotUseStaleManualStateToBypassConfirmation() {
        val h = Harness(barrierTimeoutMs = 80)
        h.online()
        h.transport.disconnect()
        h.repo.connect()
        h.transport.published.clear()

        // Fresh availability allows all-off, but the cached Manual mode is stale.
        h.emit(ProjectorH801.STATUS_TOPIC, "online")
        assertTrue(h.repo.projectorAllOff())
        assertEquals(1, h.transport.published.size)
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("Manual", h.lastPublish().payload)
        h.await { !h.repo.state.value.projectorAllOffPending }
        assertEquals(1, h.transport.published.size)
        assertTrue(h.transport.published.none { it.topic != ProjectorH801.MODE_COMMAND_TOPIC })
        assertNotNull(h.repo.state.value.lastError)
    }

    @Test fun allOffWaitsForManualConfirmationBeforeTouchingLightsOrMotor() {
        val h = Harness()
        h.online()
        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Streaming")
        val rgbBefore = h.state.rgb
        val whiteBefore = h.state.white
        val motorBefore = h.state.motorPower
        h.transport.published.clear()

        assertTrue(h.repo.projectorAllOff())
        assertEquals(1, h.transport.published.size)
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("Manual", h.lastPublish().payload)
        assertTrue(h.repo.state.value.projectorAllOffPending)
        // The barrier has not confirmed: no OFF command may have been sent.
        assertTrue(h.transport.published.none { it.topic != ProjectorH801.MODE_COMMAND_TOPIC })

        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Manual")
        h.await { h.transport.published.size == 4 }
        assertEquals(
            listOf(
                ProjectorH801.MODE_COMMAND_TOPIC,
                ProjectorH801.MOTOR_COMMAND_TOPIC,
                ProjectorH801.RGB_COMMAND_TOPIC,
                ProjectorH801.WHITE_COMMAND_TOPIC
            ),
            h.transport.published.map { it.topic }
        )
        assertEquals(
            listOf("Manual", "OFF", """{"state":"OFF","transition":0}""", """{"state":"OFF","transition":0}"""),
            h.transport.published.map { it.payload }
        )
        assertFalse(h.repo.state.value.projectorAllOffPending)
        // Reported-only: the OFF commands do not invent device state.
        assertEquals(rgbBefore, h.state.rgb)
        assertEquals(whiteBefore, h.state.white)
        assertEquals(motorBefore, h.state.motorPower)
        assertEquals(ProjectorMode.MANUAL, h.state.mode)
    }

    @Test fun allOffWhenAlreadyManualStillSendsModeThenOffWithoutWaiting() {
        val h = Harness()
        h.online()
        h.transport.published.clear()

        assertTrue(h.repo.projectorAllOff())
        assertEquals(
            listOf(
                ProjectorH801.MODE_COMMAND_TOPIC,
                ProjectorH801.MOTOR_COMMAND_TOPIC,
                ProjectorH801.RGB_COMMAND_TOPIC,
                ProjectorH801.WHITE_COMMAND_TOPIC
            ),
            h.transport.published.map { it.topic }
        )
        assertEquals("Manual", h.transport.published.first().payload)
        assertFalse(h.repo.state.value.projectorAllOffPending)
    }

    @Test fun allOffBarrierTimeoutSendsNoOffCommands() {
        val h = Harness(barrierTimeoutMs = 80)
        h.online()
        h.emit(ProjectorH801.MODE_STATE_TOPIC, "Streaming")
        h.transport.published.clear()

        assertTrue(h.repo.projectorAllOff())
        assertEquals(1, h.transport.published.size)
        assertEquals(ProjectorH801.MODE_COMMAND_TOPIC, h.lastPublish().topic)
        h.await { !h.repo.state.value.projectorAllOffPending }
        assertEquals(1, h.transport.published.size)
        assertTrue(h.transport.published.none { it.topic != ProjectorH801.MODE_COMMAND_TOPIC })
        assertNotNull(h.repo.state.value.lastError)
    }

    @Test fun allOffCancelsStaleQueuedSliderCommands() {
        val h = Harness(coalesceWindowMs = 150)
        h.online()
        h.transport.published.clear()

        assertTrue(h.repo.setProjectorRgbBrightness(10))
        assertTrue(h.repo.projectorAllOff())
        h.await { h.transport.published.count { it.topic == ProjectorH801.WHITE_COMMAND_TOPIC } == 1 }

        assertTrue(h.transport.published.none { it.payload.contains("brightness") })
        assertEquals(
            listOf(
                ProjectorH801.MODE_COMMAND_TOPIC,
                ProjectorH801.MOTOR_COMMAND_TOPIC,
                ProjectorH801.RGB_COMMAND_TOPIC,
                ProjectorH801.WHITE_COMMAND_TOPIC
            ),
            h.transport.published.map { it.topic }
        )
    }

    @Test fun rapidSliderUpdatesCoalesceToNewestValue() {
        val h = Harness(coalesceWindowMs = 80)
        h.online()
        h.transport.published.clear()

        assertTrue(h.repo.setProjectorRgbBrightness(10))
        assertTrue(h.repo.setProjectorRgbBrightness(20))
        assertTrue(h.repo.setProjectorRgbBrightness(30))
        h.await { h.transport.published.isNotEmpty() }
        Thread.sleep(150)
        assertEquals(1, h.transport.published.size)
        assertEquals(ProjectorH801.RGB_COMMAND_TOPIC, h.lastPublish().topic)
        assertEquals("""{"state":"ON","brightness":30}""", h.lastPublish().payload)
    }

    @Test fun disconnectDropsQueuedCommandsAndReconnectNeverReplaysThem() {
        val h = Harness(coalesceWindowMs = 200)
        h.online()
        h.transport.published.clear()

        assertTrue(h.repo.setProjectorRgbBrightness(90))
        h.transport.disconnect()
        Thread.sleep(300)
        assertTrue(h.transport.published.none { it.topic == ProjectorH801.RGB_COMMAND_TOPIC })

        h.repo.connect()
        Thread.sleep(100)
        assertTrue(h.transport.published.none { it.topic == ProjectorH801.RGB_COMMAND_TOPIC })
    }

    @Test fun projectorRetainedSnapshotAndAvailabilityFollowSessionRules() {
        val h = Harness()
        h.emit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"ON","brightness":128}""", retained = true)
        assertEquals(0L, h.projector.lastSeen)
        assertTrue(h.projector.online)

        h.emit(ProjectorH801.STATUS_TOPIC, "offline")
        assertFalse(h.projector.online)
        h.emit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"OFF"}""")
        assertFalse(h.projector.online)
        assertEquals(false, h.state.rgb.power)

        h.emit(ProjectorH801.STATUS_TOPIC, "online", retained = true)
        assertFalse(h.projector.online)

        h.transport.disconnect()
        h.repo.connect()
        h.emit(ProjectorH801.STATUS_TOPIC, "online", retained = true)
        assertTrue(h.projector.online)
        assertTrue(h.projector.lastSeen > 0L)
    }

    @Test fun gatewayDuplicatesCannotShadowOrCreateTheProjector() {
        val h = Harness()
        h.online()
        val before = h.state
        h.gatewayDevices = listOf(
            SmartDevice("control:${ProjectorH801.RGB_STATE_TOPIC}", DeviceKind.CONTROL, "Projector RGB gateway", stateTopic = ProjectorH801.RGB_STATE_TOPIC),
            SmartDevice(ProjectorH801.KEY, DeviceKind.PROJECTOR, "Stale projector", online = false, power = false),
            SmartDevice("control:${ProjectorH801.MODE_COMMAND_TOPIC}", DeviceKind.CONTROL, "Projector mode gateway", stateTopic = ProjectorH801.MODE_COMMAND_TOPIC),
            SmartDevice("control:clock/light/state", DeviceKind.CONTROL, "Clock light", power = true, stateTopic = "clock/light/state")
        )
        h.repo.loadGatewayControls()

        assertEquals(2, h.repo.state.value.devices.size)
        assertEquals(1, h.repo.state.value.devices.count { it.key == ProjectorH801.KEY })
        assertEquals(before, h.state)
        assertTrue(h.repo.state.value.devices.any { it.key == "control:clock/light/state" })
        assertTrue(h.repo.state.value.devices.none { it.key == "control:${ProjectorH801.RGB_STATE_TOPIC}" })

        val parsed = GatewayControls.parse("""[
          {"topic":"projector-h801/light/projector_rgb/state","writable":true,"control":"light","value":"{}"},
          {"topic":"projector-h801/select/control_mode/command","writable":true,"control":"text","value":"Manual"},
          {"topic":"clock/light/state","writable":true,"control":"light","value":"{\"state\":\"ON\"}"}
        ]""")
        assertEquals(1, parsed.size)
        assertEquals("control:clock/light/state", parsed.single().key)
    }

    @Test fun commandTopicsAndOtherShapedJsonNeverCreateAProjector() {
        val h = Harness()
        h.emit(ProjectorH801.RGB_COMMAND_TOPIC, """{"state":"ON","brightness":255,"color":{"r":255,"g":255,"b":255}}""", retained = true)
        h.emit("projector-h801/light/projector_rgb/extra", """{"state":"ON","brightness":255}""", retained = true)
        h.emit("other/light/state", """{"state":"ON","brightness":255}""", retained = true)
        assertTrue(h.repo.state.value.devices.none { it.kind == DeviceKind.PROJECTOR })
        assertTrue(h.transport.published.isEmpty())
    }
}
