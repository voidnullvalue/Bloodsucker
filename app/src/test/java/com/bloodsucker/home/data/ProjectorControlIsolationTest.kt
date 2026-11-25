package com.bloodsucker.home.data

import com.bloodsucker.home.model.DeviceKind
import com.bloodsucker.home.model.ProjectorMode
import com.bloodsucker.home.model.ProjectorState
import com.bloodsucker.home.model.SmartDevice
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused regression for the H801 all-off backlog recorded in
 * `docs/projector-h801-acceptance.md`.
 *
 * The wildcard `#` connection is flooded by the BLE bridge (~100 msg/s). The fix
 * gives the projector its own single-purpose MQTT connection that subscribes
 * only to the exact H801 state/status topics, so H801 state reports and commands
 * are no longer queued behind that fan-out. This test drives the two transports
 * independently and asserts:
 *
 *  - H801 state on the wildcard connection is ignored as a stale duplicate while
 *    the exact-topic connection owns projector state;
 *  - the all-off Manual barrier completes promptly while the wildcard is flooded
 *    and every command is published only on the exact-topic connection;
 *  - ordinary wildcard discovery still works unchanged;
 *  - a projector-connection reconnect invalidates stale availability/mode and
 *    never replays queued commands.
 */
class ProjectorControlIsolationTest {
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
        @Volatile var connected = false
        @Volatile var failPublish = false
        val published = CopyOnWriteArrayList<Published>()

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
        val main = FakeTransport()
        val projector = FakeTransport()
        val repo = HomeRepository(
            FakePreferences(),
            { main },
            { emptyList<SmartDevice>() },
            { WledMetadata() },
            autoStart = false,
            clock = { System.currentTimeMillis() },
            projectorDispatcher = Dispatchers.Unconfined,
            projectorCoalesceWindowMs = coalesceWindowMs,
            projectorBarrierTimeoutMs = barrierTimeoutMs,
            projectorPublishTimeoutMs = 500,
            projectorTransportFactory = { projector }
        )

        init { repo.connect() }

        val device: SmartDevice? get() = repo.state.value.devices.firstOrNull { ProjectorH801.isProjectorDevice(it) }
        val state: ProjectorState get() = device?.projector ?: ProjectorState()
        fun mainEmit(topic: String, payload: String, retained: Boolean = false) = main.emit(topic, payload, retained)
        fun projectorEmit(topic: String, payload: String, retained: Boolean = false) = projector.emit(topic, payload, retained)
        fun online() {
            projectorEmit(ProjectorH801.STATUS_TOPIC, "online")
            projectorEmit(ProjectorH801.MODE_STATE_TOPIC, "Manual")
            projectorEmit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"ON","brightness":128,"color":{"r":10,"g":20,"b":30}}""")
            projectorEmit(ProjectorH801.WHITE_STATE_TOPIC, """{"state":"OFF","brightness":64}""")
            projectorEmit(ProjectorH801.MOTOR_STATE_TOPIC, "ON")
            projectorEmit(ProjectorH801.MOTOR_SPEED_STATE_TOPIC, "55")
        }
        fun await(timeoutMs: Long = 2_000, condition: () -> Boolean) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            while (System.nanoTime() < deadline) {
                if (condition()) return
                Thread.sleep(2)
            }
            assertTrue("condition not met within ${timeoutMs}ms", condition())
        }
    }

    /** Sustained BLE-bridge fan-out driven on the wildcard connection only. */
    private class BleFloodOnMain(private val main: FakeTransport, private val ratePerSecond: Int = 100) {
        private val running = AtomicBoolean(false)
        private val thread = Thread({ loop() }, "ble-flood-main").apply { isDaemon = true }

        fun start() { running.set(true); thread.start() }
        fun stop() { running.set(false); thread.join(5_000) }

        private fun loop() {
            var sequence = 0
            while (running.get()) {
                repeat(ratePerSecond / 10) {
                    main.emit("ble/${"%06X".format(sequence)}/state", advertisement(sequence))
                    sequence++
                }
                Thread.sleep(97)
            }
        }

        private fun advertisement(sequence: Int): String =
            """{"address":"B0:${sequence % 256}","alias":"BLE device $sequence","rssi":-${60 + sequence % 30},""" +
                """"adapter":"/org/bluez/hci0","last_seen":"2026-09-20T04:33:13.673724Z"}"""
    }

    @Test fun wildcardH801DuplicatesAreIgnoredAndExactClientOwnsState() {
        val h = Harness()

        // The wildcard connection also carries the projector topics, but they are
        // stale duplicates and must not create/advance the projector.
        h.mainEmit(ProjectorH801.STATUS_TOPIC, "online", retained = true)
        h.mainEmit(ProjectorH801.MODE_STATE_TOPIC, "Manual", retained = true)
        h.mainEmit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"ON","brightness":255}""", retained = true)
        assertNull("wildcard duplicate must not create the projector", h.device)

        h.projectorEmit(ProjectorH801.STATUS_TOPIC, "online")
        h.projectorEmit(ProjectorH801.MODE_STATE_TOPIC, "Manual")
        h.projectorEmit(ProjectorH801.RGB_STATE_TOPIC, """{"state":"ON","brightness":128,"color":{"r":10,"g":20,"b":30}}""")
        val device = h.device
        assertNotNull(device)
        assertEquals(128, h.state.rgb.brightness)
        assertEquals(ProjectorMode.MANUAL, h.state.mode)
        // Nothing was ever published by a state report.
        assertTrue(h.main.published.isEmpty())
        assertTrue(h.projector.published.isEmpty())
    }

    @Test fun wildcardDiscoveryIsUnchangedByTheDedicatedClient() {
        val h = Harness()
        h.mainEmit("wled/AABBCC/status", "online")
        h.mainEmit("kasa/3C64CF563CE3/state", """{"state":"ON","brightness":50}""")
        h.mainEmit(ProjectorH801.STATUS_TOPIC, "online", retained = true)

        val keys = h.repo.state.value.devices.map { it.key }
        assertTrue(keys.contains("wled:AABBCC"))
        assertTrue(keys.contains("kasa:3C64CF563CE3"))
        // The projector is still never created from the wildcard.
        assertTrue(h.repo.state.value.devices.none { it.kind == DeviceKind.PROJECTOR })
    }

    @Test fun allOffManualBarrierCompletesWhileWildcardIsFlooded() {
        val h = Harness()
        h.online()
        h.projectorEmit(ProjectorH801.MODE_STATE_TOPIC, "Streaming")
        assertEquals(ProjectorMode.STREAMING, h.state.mode)
        h.main.published.clear()
        h.projector.published.clear()

        val flood = BleFloodOnMain(h.main)
        flood.start()
        try {
            Thread.sleep(200)
            assertTrue(h.repo.projectorAllOff())
            // Only the Manual switch is written until the barrier confirms.
            assertEquals(listOf(ProjectorH801.MODE_COMMAND_TOPIC), h.projector.published.map { it.topic })
            assertTrue(h.main.published.isEmpty())

            val startedAt = System.nanoTime()
            // The firmware confirms Manual while the wildcard connection floods.
            h.projectorEmit(ProjectorH801.MODE_STATE_TOPIC, "Manual")
            h.await(1_500) { h.projector.published.size == 4 }
            val latencyMs = (System.nanoTime() - startedAt) / 1_000_000

            assertEquals(
                listOf(
                    ProjectorH801.MODE_COMMAND_TOPIC,
                    ProjectorH801.MOTOR_COMMAND_TOPIC,
                    ProjectorH801.RGB_COMMAND_TOPIC,
                    ProjectorH801.WHITE_COMMAND_TOPIC
                ),
                h.projector.published.map { it.topic }
            )
            assertEquals(
                listOf("Manual", "OFF", """{"state":"OFF","transition":0}""", """{"state":"OFF","transition":0}"""),
                h.projector.published.map { it.payload }
            )
            assertFalse(h.repo.state.value.projectorAllOffPending)
            assertEquals(null, h.repo.state.value.lastError)
            // Every all-off command went out on the exact-topic connection only.
            assertTrue(h.main.published.isEmpty())
            assertTrue("Manual barrier took ${latencyMs}ms under flood", latencyMs < 1_500)
        } finally {
            flood.stop()
        }
        // The flood cannot inject projector state or stream overrides.
        assertEquals(ProjectorMode.MANUAL, h.state.mode)
        assertEquals(128, h.state.rgb.brightness)
    }

    @Test fun projectorReconnectInvalidatesEpochsAndNeverReplaysQueuedCommands() {
        val h = Harness(barrierTimeoutMs = 200)
        h.online()
        h.projectorEmit(ProjectorH801.MODE_STATE_TOPIC, "Streaming")

        h.projector.published.clear()
        h.projector.disconnect()
        h.projector.connect("tcp://test", "h801-reconnect")

        // Observed before the reconnect: must not authorize a command now.
        assertFalse(h.repo.setProjectorRgbPower(false))
        assertTrue(h.projector.published.isEmpty())

        h.projectorEmit(ProjectorH801.STATUS_TOPIC, "online", retained = true)
        assertFalse("mode from the old epoch must not authorize", h.repo.setProjectorRgbPower(false))
        h.projectorEmit(ProjectorH801.MODE_STATE_TOPIC, "Manual", retained = true)
        assertTrue(h.repo.setProjectorRgbPower(false))
        assertEquals(ProjectorH801.RGB_COMMAND_TOPIC, h.projector.published.last().topic)
        assertTrue(h.main.published.isEmpty())
    }

    @Test fun disconnectOfExactClientDropsQueuedSliderAndNeverReplaysIt() {
        val h = Harness(coalesceWindowMs = 200)
        h.online()
        h.projector.published.clear()

        assertTrue(h.repo.setProjectorRgbBrightness(90))
        h.projector.disconnect()
        Thread.sleep(300)
        assertTrue(h.projector.published.none { it.topic == ProjectorH801.RGB_COMMAND_TOPIC })

        h.projector.connect("tcp://test", "h801-reconnect")
        Thread.sleep(150)
        assertTrue(h.projector.published.none { it.topic == ProjectorH801.RGB_COMMAND_TOPIC })
        // Main wildcard still refused to emit any projector command.
        assertTrue(h.main.published.isEmpty())
    }
}
