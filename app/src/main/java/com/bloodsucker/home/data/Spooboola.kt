package com.bloodsucker.home.data

import com.bloodsucker.home.model.DeviceKind
import com.bloodsucker.home.model.Reading
import com.bloodsucker.home.model.SmartDevice
import org.json.JSONObject

/**
 * Native MQTT adapter for spooboola-6-1's ESP32 bridge.
 * The fixture publishes retained <prefix>/state and <prefix>/availability.
 * Only these two topics identify a device; command topics never create cards.
 */
object Spooboola {
    private val identity = Regex("^([A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*)/(state|availability)$")
    private val safePrefix = Regex("^[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*$")
    private val channelCommand = Regex("^channel/(\\d{1,2})$")
    private val groupCommand = Regex("^group/(\\d)$")

    data class Message(val device: SmartDevice, val availability: Boolean)

    fun parse(topic: String, payload: String, now: Long): Message? {
        val match = identity.matchEntire(topic) ?: return null
        val prefix = match.groupValues[1]
        // Firmware defaults to spoo, but allows a configurable topic prefix.
        // Recognize other prefixes only when a full firmware-specific state is present.
        val key = "spooboola:$prefix"
        val name = if (prefix == "spoo") "Spooboola" else "Spooboola ($prefix)"
        if (match.groupValues[2] == "availability") {
            if (prefix != "spoo" && !prefix.startsWith("spoo-") && !prefix.startsWith("spooboola")) return null
            if (payload != "online" && payload != "offline") return null
            return Message(SmartDevice(key, DeviceKind.SPOOBOOLA, name,
                online = payload == "online", explicitAvailability = true, stateTopic = "$prefix/state",
                lastSeen = now), true)
        }
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        if (!json.has("channel_count") || !json.has("available_mask") ||
            !json.has("active_mask") || !json.has("duty") ||
            !json.has("effect") || !json.has("effects") || !json.has("firmware")) return null
        val duties = json.optJSONArray("duty") ?: return null
        val channelCount = json.optInt("channel_count", -1)
        if (channelCount !in 1..32 || duties.length() < channelCount) return null
        val effects = json.optJSONObject("effects") ?: return null
        val audio = json.optJSONObject("audio")
        val mode = effects.optInt("mode", -1)
        val effect = effects.optInt("effect", -1)
        val brightness = effects.optInt("brightness", -1)
        val speed = effects.optInt("speed", -1)
        if (mode !in 0..4 || effect !in EFFECTS.indices ||
            brightness !in 0..1000 || speed !in 0..1000) return null
        val duty = (0 until channelCount).map { duties.optInt(it, -1) }
        if (duty.any { it !in 0..1000 }) return null
        val readings = buildList {
            add(Reading("Mode", MODES[mode]))
            add(Reading("Effect", EFFECTS[effect]))
            add(Reading("Speed", speed.toString()))
            add(Reading("Fixture mask", effects.optInt("fixture_mask").toString()))
            add(Reading("Available mask", json.optLong("available_mask").toString()))
            json.optJSONObject("effect")?.let { basic ->
                add(Reading("Basic type", basic.optInt("type").toString()))
                add(Reading("Basic mask", basic.optLong("mask").toString()))
                add(Reading("Basic level", basic.optInt("level").toString()))
                add(Reading("Basic period", basic.optInt("period_ms").toString()))
            }
            add(Reading("Active channels", Integer.bitCount(json.optLong("active_mask").toInt()).toString()))
            add(Reading("Available channels", Integer.bitCount(json.optLong("available_mask").toInt()).toString()))
            add(Reading("Firmware", json.optString("firmware")))
            if (audio != null) {
                add(Reading("Audio enabled", if (audio.optBoolean("enabled")) "Yes" else "No"))
                add(Reading("Audio available", if (audio.optBoolean("available")) "Yes" else "No"))
            }
            duty.forEachIndexed { i, value -> add(Reading("Channel $i", value.toString())) }
        }
        val running = effects.optBoolean("running")
        return Message(SmartDevice(key, DeviceKind.SPOOBOOLA, name,
            online = true, lastSeen = now, stateTopic = "$prefix/state",
            power = json.optLong("active_mask") != 0L || running,
            level = brightness, effect = EFFECTS[effect], readings = readings,
            detail = MODES[mode]), false)
    }

    fun prefix(device: SmartDevice): String? {
        if (device.kind != DeviceKind.SPOOBOOLA || !device.key.startsWith("spooboola:")) return null
        val prefix = device.key.removePrefix("spooboola:")
        return prefix.takeIf { safePrefix.matches(it) && device.stateTopic == "$it/state" }
    }

    fun command(device: SmartDevice, action: String, value: Int = 0): Pair<String, String>? {
        val prefix = prefix(device) ?: return null
        val suffix: String
        val payload: String
        when (action) {
            "all_off" -> { suffix = "all_off"; payload = "off" }
            "random" -> { suffix = "effects/random"; payload = "1" }
            "mode" -> { if (value !in 0..4) return null
                suffix = "effects/set"; payload = "mode=$value" }
            "effect" -> { if (value !in EFFECTS.indices) return null
                suffix = "effects/set"; payload = "effect=$value" }
            "brightness", "speed" -> { if (value !in 0..1000) return null
                suffix = "effects/set"; payload = "$action=$value" }
            "fixture_mask", "cycle_seconds" -> {
                if (action == "fixture_mask" && value !in 1..65535 || action == "cycle_seconds" && value !in 0..3600) return null
                suffix = "effects/set"; payload = "$action=$value"
            }
            "preset" -> { if (value !in 0..7) return null
                suffix = "preset/set"; payload = value.toString() }
            else -> {
                if (action.startsWith("basic:")) {
                    val fields = action.removePrefix("basic:").split(":").map { it.toLongOrNull() ?: return null }
                    if (fields.size != 4 || fields[0] !in 0L..5L || fields[1] !in 0L..0xffffffffL || fields[2] !in 0L..1000L || fields[3] !in 100L..60000L || (fields[0] != 0L && fields[1] == 0L)) return null
                    return "$prefix/effect/set" to "type=${fields[0]},mask=${fields[1]},level=${fields[2]},period=${fields[3]}"
                }
                if (action.startsWith("audio:")) {
                    val fields = action.removePrefix("audio:").split(":").map { it.toIntOrNull() ?: return null }
                    if (fields.size != 5 || fields[0] !in 0..1 || fields[1] !in -2..21 || fields[1] in listOf(3,4) || fields.drop(2).any { it !in 0..1000 }) return null
                    return "$prefix/audio/set" to "enabled=${fields[0]},gpio=${fields[1]},sensitivity=${fields[2]},attack=${fields[3]},decay=${fields[4]}"
                }
                val channel = channelCommand.matchEntire(action)
                val group = groupCommand.matchEntire(action)
                if (value !in 0..1000) return null
                when {
                    channel != null && channel.groupValues[1].toInt() in 0..31 -> {
                        suffix = "channel/${channel.groupValues[1]}/set"; payload = value.toString()
                    }
                    group != null && group.groupValues[1].toInt() in 0..7 -> {
                        suffix = "group/${group.groupValues[1]}/set"; payload = value.toString()
                    }
                    else -> return null
                }
            }
        }
        return "$prefix/$suffix" to payload
    }

    val MODES = listOf("Manual", "Autonomous", "Audio reactive", "DDP / external", "Off")
    val EFFECTS = listOf("Off", "Abyss", "Reactor", "Cyberpunk", "Inferno", "Glacier",
        "Black Mass", "Hyperspace", "Acid Trip", "Christmas", "Nebula", "Thunderstorm",
        "Miami Vice", "Aurora", "Ocean", "Lava", "Polyrhythm", "Orbital", "Pendulum",
        "Living Machine", "Call and Response", "Entropy", "Heartbeat", "Eclipse",
        "Disco Classic", "Fire", "Bassquake", "Deathpact", "Frequency Split",
        "Drop Detector", "Industrial", "Synthwave", "Ambient Reactive",
        "Audio Disco", "Audio Fire")
}
