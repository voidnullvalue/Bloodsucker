package com.bloodsucker.home.data

import com.bloodsucker.home.model.*

/** Normalized bridge contract. Each optional controller id owns an independent topic root. */
internal object GarageDoor {
    private val status = Regex("""(garage(?:/[A-Za-z0-9_-]+)?)/(availability|door/state|door/contact|door/error)""")

    fun parse(topic: String, bytes: ByteArray, now: Long): SmartDevice? {
        val (root, field) = status.matchEntire(topic)?.destructured ?: return null
        val payload = if (bytes.size <= 1024) bytes.decodeToString() else null
        val garage = when (field) {
            "door/contact" -> GarageState(contact = when (payload) { "0" -> 0; "1" -> 1; else -> null })
            "door/state" -> GarageState(position = DoorPosition.entries.find { it.name == payload } ?: DoorPosition.UNKNOWN)
            "door/error" -> GarageState(fault = when {
                bytes.isEmpty() -> null
                payload.isNullOrBlank() -> "Invalid fault report"
                else -> payload.trim()
            })
            else -> GarageState()
        }
        return SmartDevice(
            "garage:$root", DeviceKind.GARAGE_DOOR, "Garage Door",
            online = field == "availability" && payload == "online",
            explicitAvailability = field == "availability", lastSeen = now,
            stateTopic = topic, commandTopic = "$root/door/set", garage = garage
        )
    }

    fun merge(old: SmartDevice?, update: SmartDevice, retained: Boolean, session: Long): SmartDevice {
        val previous = old?.garage ?: GarageState(session = session)
        val topic = update.stateTopic
        // Late retained snapshots cannot supersede live reports on the same topic.
        if (old != null && retained && topic in previous.liveTopics) return old
        val incoming = requireNotNull(update.garage)
        val next = when {
            update.explicitAvailability -> previous
            topic.endsWith("/contact") -> previous.copy(contact = incoming.contact)
            topic.endsWith("/error") -> previous.copy(fault = incoming.fault)
            else -> previous.copy(position = incoming.position)
        }
        val reached = when (previous.pending?.motion) {
            DoorMotion.OPEN -> next.position == DoorPosition.OPEN
            DoorMotion.CLOSE -> next.position == DoorPosition.CLOSED
            null -> false
        }
        return update.copy(
            online = if (update.explicitAvailability) update.online else old?.online == true,
            explicitAvailability = update.explicitAvailability || old?.explicitAvailability == true,
            lastSeen = if (retained) old?.lastSeen ?: 0L else update.lastSeen,
            garage = next.copy(
                liveTopics = if (retained) previous.liveTopics else previous.liveTopics + topic,
                pending = if (reached) null else previous.pending,
                unconfirmed = previous.unconfirmed && previous.position == next.position
            )
        )
    }
}
