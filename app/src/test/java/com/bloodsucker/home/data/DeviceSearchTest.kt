package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import org.junit.Assert.*
import org.junit.Test

class DeviceSearchTest {
    private val devices = listOf(
        SmartDevice("wled:AA0011", DeviceKind.WLED, "Tree lights", room = "Living room"),
        SmartDevice("govee:AA0022", DeviceKind.GOVEE, "Hall sensor", room = "Hallway", readings = listOf(Reading("Temperature", "72°F"))),
        SmartDevice("control:filament-lamp/switch/display_power/state", DeviceKind.CONTROL, "Display power", room = "Filament Lamp", online = false, controlType = "switch"),
        SmartDevice(EsphomeDiscovery.KEY, DeviceKind.ESPHOME, "Air Purifier Lighting", room = "Bedroom")
    )

    @Test fun blankQueryReturnsAllDevicesInSavedOrder() {
        assertEquals(devices, DeviceSearch.filter(devices, "  "))
    }

    @Test fun caseInsensitiveTermsCanMatchDifferentFields() {
        assertEquals(listOf(devices[0]), DeviceSearch.filter(devices, "LIVING tree"))
        assertEquals(listOf(devices[1]), DeviceSearch.filter(devices, "hall temperature"))
    }

    @Test fun searchWorksAcrossKindsAndOfflineDevices() {
        assertEquals(listOf(devices[2]), DeviceSearch.filter(devices, "filament lamp display"))
        assertEquals(listOf(devices[3]), DeviceSearch.filter(devices, "e1.31"))
        assertEquals(emptyList<SmartDevice>(), DeviceSearch.filter(devices, "not present"))
    }

    @Test fun matchingResultsPreserveOrder() {
        assertEquals(listOf(devices[0], devices[3]), DeviceSearch.filter(devices, "light"))
    }
}
