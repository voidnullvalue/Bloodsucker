package com.bloodsucker.home.model

enum class DoorPosition(val label: String) { OPEN("Open"), CLOSED("Closed"), UNKNOWN("Unknown") }
enum class DoorMotion(val label: String, val from: DoorPosition) {
    OPEN("Open", DoorPosition.CLOSED),
    CLOSE("Close", DoorPosition.OPEN)
}

class PendingMotion(val motion: DoorMotion)

data class GarageState(
    val position: DoorPosition = DoorPosition.UNKNOWN,
    val fault: String? = null,
    val liveTopics: Set<String> = emptySet(),
    val session: Long = 0,
    val pending: PendingMotion? = null,
    val unconfirmed: Boolean = false,
    val contact: Int? = null,
    val receipt: String? = null
)

fun SmartDevice.canMoveDoor(motion: DoorMotion): Boolean =
    kind == DeviceKind.GARAGE_DOOR && online && explicitAvailability &&
        garage != null && garage.position == motion.from && garage.fault == null && garage.pending == null
