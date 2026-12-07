package com.bloodsucker.home.ui

import com.bloodsucker.home.model.AppState
import com.bloodsucker.home.model.ConnectionState
import com.bloodsucker.home.model.DeviceKind

/** Presentation only: never use these values to authorize MQTT commands. */
internal data class AvailabilityPresentation(
    val brokerOnline: Boolean = false,
    val devices: Map<String, Boolean> = emptyMap()
)

/** Delay the transition from known online to offline. Recovery is immediate. */
internal class OfflineGrace(private val graceMs: Long) {
    private var shownOnline = false
    private var offlineSince: Long? = null

    fun sample(online: Boolean, now: Long): Boolean {
        if (online) {
            shownOnline = true
            offlineSince = null
        } else if (shownOnline) {
            val since = offlineSince ?: now.also { offlineSince = it }
            if (now - since >= graceMs) {
                shownOnline = false
                offlineSince = null
            }
        }
        return shownOnline
    }
}

internal class AvailabilityTracker(
    private val brokerGraceMs: Long = 15_000L,
    private val deviceGraceMs: Long = 30_000L
) {
    private val broker = OfflineGrace(brokerGraceMs)
    private val devices = mutableMapOf<String, OfflineGrace>()

    fun sample(state: AppState, now: Long): AvailabilityPresentation {
        val keys = state.devices.mapTo(mutableSetOf()) { it.key }
        devices.keys.retainAll(keys)
        val visible = state.devices.associate { device ->
            val online = device.online && (device.kind != DeviceKind.PROJECTOR || state.projectorLinkAvailable)
            device.key to devices.getOrPut(device.key) { OfflineGrace(deviceGraceMs) }.sample(online, now)
        }
        return AvailabilityPresentation(broker.sample(state.connection == ConnectionState.CONNECTED, now), visible)
    }
}
