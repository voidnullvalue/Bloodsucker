package com.bloodsucker.home.ui

import com.bloodsucker.home.model.*
import org.junit.Assert.*
import org.junit.Test

class AvailabilityPresentationTest {
    @Test fun brokerStateStartsConnectingAndHasNoTerminalDisconnectedValue() {
        assertEquals(ConnectionState.CONNECTING, AppState().connection)
        assertEquals(setOf(ConnectionState.CONNECTING, ConnectionState.CONNECTED), ConnectionState.values().toSet())
    }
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
        val reconnecting = online.copy(connection = ConnectionState.CONNECTING, devices = online.devices.map { it.copy(online = false) })
        assertTrue(tracker.sample(online, 0).brokerOnline)
        val grace = tracker.sample(reconnecting, 1)
        assertTrue(grace.brokerOnline)
        assertEquals(true, grace.devices["a"])
        val justBeforeBrokerTimeout = tracker.sample(reconnecting, 15_000)
        assertTrue(justBeforeBrokerTimeout.brokerOnline)
        assertEquals(true, justBeforeBrokerTimeout.devices["a"])
        val brokerTimedOut = tracker.sample(reconnecting, 15_001)
        assertFalse(brokerTimedOut.brokerOnline)
        assertEquals(true, brokerTimedOut.devices["a"])
        assertEquals(true, tracker.sample(reconnecting, 30_000).devices["a"])
        assertEquals(false, tracker.sample(reconnecting, 30_001).devices["a"])
        assertEquals(ConnectionState.CONNECTING, reconnecting.connection)
        assertFalse(reconnecting.devices.single().online)
    }
    @Test fun dedicatedProjectorLinkAlsoDebounces() {
        val tracker = AvailabilityTracker()
        val live = AppState(connection = ConnectionState.CONNECTED, projectorLinkAvailable = true,
            devices = listOf(SmartDevice("p", DeviceKind.PROJECTOR, "Projector")))
        assertEquals(true, tracker.sample(live, 0).devices["p"])
        val lost = live.copy(projectorLinkAvailable = false)
        assertEquals(true, tracker.sample(lost, 100).devices["p"])
        assertEquals(false, tracker.sample(lost, 30_100).devices["p"])
        assertTrue(tracker.sample(lost, 30_100).brokerOnline)
    }
}
