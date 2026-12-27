package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import org.junit.Assert.*
import org.junit.Test

class GarageDoorTest {
    private class FakePreferences : HomePreferences {
        val strings = mutableMapOf<String, String>()
        val sets = mutableMapOf<String, Set<String>>()
        override fun getString(key: String, defaultValue: String?) = strings[key] ?: defaultValue
        override fun getStringSet(key: String, defaultValue: Set<String>) = sets[key] ?: defaultValue
        override fun putString(key: String, value: String) { strings[key] = value }
        override fun putStringSet(key: String, values: Set<String>) { sets[key] = values.toSet() }
    }

    private class Simulator : HomeTransport {
        lateinit var connection: (Boolean, String?) -> Unit
        lateinit var message: (String, ByteArray, Boolean) -> Unit
        val commands = mutableListOf<Pair<String, String>>()
        var reject = false
        var deferCompletion = false
        lateinit var complete: (Boolean) -> Unit

        override fun publishWithCompletion(topic: String, payload: String, onComplete: (Boolean) -> Unit): Boolean {
            if (!publish(topic, payload)) return false
            if (deferCompletion) complete = onComplete else onComplete(true)
            return true
        }

        override fun setListener(onConnection: (Boolean, String?) -> Unit, onMessage: (String, ByteArray, Boolean) -> Unit) {
            connection = onConnection
            message = onMessage
        }

        override fun connect(uriText: String, clientId: String) = connection(true, null)
        override fun disconnect() = connection(false, null)
        override fun publish(topic: String, payload: String): Boolean {
            if (reject) return false
            commands += topic to payload
            return true
        }

        fun emit(field: String, value: String, retained: Boolean = false) =
            message("garage/$field", value.toByteArray(), retained)
    }

    private val sim = Simulator()
    private val repo = HomeRepository(FakePreferences(), { sim }, { emptyList() }, { WledMetadata() }, autoStart = false)
        .also { sim.connection(true, null) }
    private val door get() = repo.state.value.devices.single()

    private fun blocked() {
        for (motion in DoorMotion.entries) {
            assertFalse(door.canMoveDoor(motion))
            assertFalse(repo.moveDoor(door, motion))
        }
    }

    @Test fun supervisedRequestUsesLiveChallengeWithoutPhoneCredentials() {
        sim.emit("availability", "online")
        sim.emit("door/state", "UNKNOWN")
        sim.emit("door/contact", "0")
        assertEquals(0, door.garage?.contact)
        assertEquals(DoorPosition.UNKNOWN, door.garage?.position)
        sim.emit("door/contact", "1")
        assertEquals(1, door.garage?.contact)
        assertEquals(DoorPosition.UNKNOWN, door.garage?.position)
        sim.emit("door/challenge", "a".repeat(32), retained = true)
        assertFalse(repo.supervisedDoor(door, DoorMotion.CLOSE))
        sim.emit("door/challenge", "a".repeat(32))
        assertTrue(repo.supervisedDoor(door, DoorMotion.OPEN))
        val (topic, payload) = sim.commands.single()
        assertEquals("garage/door/set", topic)
        assertTrue(payload.matches(Regex("OPEN a{32} [0-9a-f]{32}")))
        val nonce = payload.substringAfterLast(' ')
        sim.emit("door/result", """{"action":"OPEN","nonce":"$nonce","code":"ACK"}""")
        assertTrue(door.garage?.receipt?.contains("acknowledged") == true)
        assertEquals(DoorPosition.UNKNOWN, door.garage?.position)
        assertTrue(repo.supervisedDoor(door, DoorMotion.CLOSE))
        assertTrue(sim.commands.last().second.startsWith("CLOSE "))
        sim.disconnect()
        sim.connection(true, null)
        sim.emit("availability", "online")
        assertFalse(repo.supervisedDoor(door, DoorMotion.OPEN))
        assertEquals(2, sim.commands.size)
    }

    @Test fun retainedBridgeSnapshotFormsOneEditableDashboardGroup() {
        val error = "SENSOR_MAGNET_MISSING: position unknown, commands disabled"
        sim.emit("door/set", "OPEN", true)
        assertTrue(repo.state.value.devices.isEmpty())
        sim.emit("door/error", error, true)
        sim.emit("door/state", "UNKNOWN", true)
        sim.emit("availability", "online", true)
        assertTrue(door.online)
        assertEquals(error, door.garage?.fault)
        assertEquals(DoorPosition.UNKNOWN, door.garage?.position)
        blocked()
        val devices = repo.state.value.devices
        val group = DashboardModel.groups(devices, DashboardPreferences()).single()
        assertEquals(DeviceKind.GARAGE_DOOR, group.primary.kind)
        assertEquals("Garage Door", group.name)
        assertNull(group.powerDevice)
        assertTrue(DashboardModel.quickChoices(group).isEmpty())
        val prefs = DashboardPreferences(names = mapOf(group.key to "Bay"), rooms = mapOf(group.key to "Shop"))
        val renamed = DashboardModel.groups(devices, prefs).single()
        assertEquals("Bay", renamed.name)
        assertEquals("Shop", renamed.room)
        sim.emit("availability", "offline")
        assertFalse(door.online)
        assertEquals(error, door.garage?.fault)
        blocked()
    }

    @Test fun onlyAuthoritativePositionCompletesARequest() {
        sim.emit("door/state", "CLOSED", true)
        blocked()
        sim.emit("availability", "online", true)
        val snapshot = door
        assertFalse(repo.moveDoor(door, DoorMotion.CLOSE))
        assertTrue(repo.moveDoor(snapshot, DoorMotion.OPEN))
        assertFalse(repo.moveDoor(snapshot, DoorMotion.OPEN))
        sim.emit("door/state", "CLOSED")
        assertEquals(DoorPosition.CLOSED, door.garage?.position)
        blocked()
        sim.emit("door/state", "OPEN")
        assertTrue(repo.moveDoor(door, DoorMotion.CLOSE))
        assertEquals(DoorPosition.OPEN, door.garage?.position)
        blocked()
        sim.disconnect()
        blocked()
        sim.connection(true, null)
        sim.emit("availability", "online", true)
        blocked()
        sim.emit("door/state", "CLOSED", true)
        assertTrue(door.canMoveDoor(DoorMotion.OPEN))
        assertFalse(repo.moveDoor(snapshot, DoorMotion.OPEN))
        assertEquals(listOf("garage/door/set" to "OPEN", "garage/door/set" to "CLOSE"), sim.commands)
    }

    @Test fun malformedAndStaleReportsFailClosed() {
        sim.emit("availability", "online")
        sim.emit("door/state", "OPEN")
        val beforeFault = door
        sim.emit("door/error", "obstruction")
        assertFalse(repo.moveDoor(beforeFault, DoorMotion.CLOSE))
        blocked()
        sim.emit("door/error", " ")
        blocked()
        sim.emit("door/error", "")
        assertTrue(door.canMoveDoor(DoorMotion.CLOSE))
        for (value in listOf("UNKNOWN", "OPENED", "", "x".repeat(70000))) {
            sim.emit("door/state", value)
            blocked()
        }
        sim.emit("door/state", "OPEN")
        sim.emit("availability", "broken")
        sim.emit("availability", "online", true)
        blocked()
        sim.emit("availability", "online")
        sim.reject = true
        assertFalse(repo.moveDoor(door, DoorMotion.CLOSE))
        assertTrue(door.garage!!.unconfirmed)
        assertTrue(sim.commands.isEmpty())
    }

    @Test fun delayedWriteFailureCannotUnlockANewerRequest() {
        sim.deferCompletion = true
        sim.emit("availability", "online")
        sim.emit("door/state", "CLOSED")
        assertTrue(repo.moveDoor(door, DoorMotion.OPEN))
        val stale = sim.complete
        sim.emit("door/state", "OPEN")
        assertTrue(repo.moveDoor(door, DoorMotion.CLOSE))
        stale(false)
        blocked()
        sim.complete(false)
        assertEquals(DoorPosition.OPEN, door.garage?.position)
        assertTrue(door.garage!!.unconfirmed)
        assertTrue(door.canMoveDoor(DoorMotion.CLOSE))
    }

    @Test fun independentControllerRoots() {
        sim.emit("availability", "offline")
        sim.emit("east/availability", "online")
        sim.emit("east/door/state", "OPEN")
        val east = repo.state.value.devices.single { it.online }
        assertTrue(repo.moveDoor(east, DoorMotion.CLOSE))
        assertEquals("garage/east/door/set" to "CLOSE", sim.commands.single())
    }
}
