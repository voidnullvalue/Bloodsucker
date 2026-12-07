package com.bloodsucker.home.ui

import com.bloodsucker.home.model.*
import org.junit.Assert.*
import org.junit.Test

class AvailabilityPresentationTest {
    @Test fun firstOfflineObservationIsNotPretendedOnline() {
        assertFalse(OfflineGrace(5_000).sample(false, 0))
    }
    @Test fun transientDropoutIsInvisibleAndRecoveryResetsGrace() {
        val grace = OfflineGrace(5_000)
        assertTrue(grace.sample(true, 0))
        assertTrue(grace.sample(false, 100))
        assertTrue(grace.sample(false, 5_099))
        assertTrue(grace.sample(true, 5_100))
        assertTrue(grace.sample(false, 5_200))
        assertFalse(grace.sample(false, 10_200))
        assertTrue(grace.sample(true, 10_201))
    }
    @Test fun brokerAndDeviceHaveIndependentGraceAndRawStateIsUnchanged() {
        val tracker = AvailabilityTracker()
        val online = AppState(connection = ConnectionState.CONNECTED, devices = listOf(SmartDevice("a", DeviceKind.ESPHOME, "A")))
        val offline = online.copy(connection = ConnectionState.DISCONNECTED, devices = online.devices.map { it.copy(online = false) })
        assertTrue(tracker.sample(online, 0).brokerOnline)
        val grace = tracker.sample(offline, 1)
        assertTrue(grace.brokerOnline)
        assertEquals(true, grace.devices["a"])
        assertFalse(tracker.sample(offline, 130_001).brokerOnline)
        assertEquals(true, tracker.sample(offline, 130_001).devices["a"])
        assertEquals(false, tracker.sample(offline, 30_001).devices["a"])
        assertEquals(ConnectionState.DISCONNECTED, offline.connection)
        assertFalse(offline.devices.single().online)
    }
    @Test fun dedicatedProjectorLinkAlsoDebounces() {
        val tracker = AvailabilityTracker()
        val live = AppState(connection = ConnectionState.CONNECTED, projectorLinkAvailable = true,
            devices = listOf(SmartDevice("p", DeviceKind.PROJECTOR, "Projector")))
        assertEquals(true, tracker.sample(live, 0).devices["p"])
        val lost = live.copy(projectorLinkAvailable = false)
        assertEquals(true, tracker.sample(lost, 100).devices["p"])
        assertEquals(false, tracker.sample(lost, 30_100).devices["p"])
        assertTrue(tracker.sample(lost, 5_100).brokerOnline)
    }
}
