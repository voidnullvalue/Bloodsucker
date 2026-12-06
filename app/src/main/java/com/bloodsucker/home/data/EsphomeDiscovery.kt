package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import org.json.JSONObject
import java.util.Locale

/** Conventional ESPHome MQTT telemetry and explicit native Air Purifier controls. */
object EsphomeDiscovery {
    const val KEY = "esphome:air-purifier"
    const val PREFIX = "air-purifier/"
    const val STATE = PREFIX + "light/state"
    const val COMMAND = PREFIX + "light/command"
    const val STATUS = PREFIX + "status"
    const val LIVE_STATE = PREFIX + "ledfx/state"
    const val LIVE_COMMAND = PREFIX + "ledfx/command"
    const val RESTART = PREFIX + "button/restart/command"
    val priorityTopics = listOf(STATUS, STATE, LIVE_STATE)
    val commands = setOf(COMMAND, LIVE_COMMAND, RESTART)
    val effects = listOf("None", "E1.31", "Pulse", "Fast Pulse", "Asymmetrical Pulse", "Random",
        "Custom Random", "IMMAGRIPNSIP", "Strobe", "Custom Strobe", "Flicker", "Custom Flicker",
        "Rainbow", "Rainbow Effect With Custom Values", "Color Wipe", "Color Wipe Effect With Custom Values",
        "Scan", "Scan Effect With Custom Values", "Twinkle", "Twinkle Effect With Custom Values",
        "Random Twinkle", "Random Twinkle Effect With Custom Values", "Fireworks",
        "Fireworks Effect With Custom Values", "Addressable Flicker", "Flicker Effect With Custom Values")
    private val telemetry = Regex("^([a-zA-Z0-9_-]+)/(sensor|text_sensor|binary_sensor)/([a-zA-Z0-9_-]+)/state$")
    private val discovery = Regex("^esphome/discover/([a-zA-Z0-9_-]+)$")
    fun owns(topic: String) = topic.startsWith(PREFIX)
    fun isAir(device: SmartDevice) = device.key == KEY && device.kind == DeviceKind.ESPHOME
    fun label(value: String) = value.replace('_', ' ').replace('-', ' ').split(' ')
        .joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
    fun power(raw: String): Boolean? = when (raw.trim().uppercase()) { "ON" -> true; "OFF" -> false; else -> null }

    fun parseAir(topic: String, raw: String, now: Long): SmartDevice? {
        val base = SmartDevice(KEY, DeviceKind.ESPHOME, "Air Purifier Lighting", online = false, lastSeen = now)
        return when (topic) {
            STATUS -> EsphomeLight.parseAvailability(raw)?.let { base.copy(online = it, explicitAvailability = true) }
            LIVE_STATE -> power(raw)?.let { base.copy(liveMode = it) }
            STATE -> {
                val light = ProjectorH801.parseLight(raw)
                val effect = runCatching { JSONObject(raw).opt("effect") as? String }.getOrNull()
                    ?.takeIf { it.isNotBlank() && it.length <= 128 }
                if (light == null && effect == null) null
                else base.copy(power = light?.power, level = light?.brightness, color = light?.color?.toHex(), effect = effect)
            }
            else -> reading(topic, raw)?.let { base.copy(readings = listOf(it.second)) }
        }
    }

    /** Read-only discovery: conventional topics alone never confer write authority. */
    fun parseTelemetry(topic: String, raw: String, now: Long): SmartDevice? {
        discovery.matchEntire(topic)?.let { m ->
            val node = m.groupValues[1]
            if (node in setOf("air-purifier", "geo-lamp", "projector-h801")) return null
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (obj.optString("name") != node || obj.optString("version").isBlank()) return null
            val readings = listOfNotNull(
                obj.optString("ip").takeIf { it.isNotBlank() }?.let { Reading("IP Address", it) },
                obj.optString("version").takeIf { it.isNotBlank() }?.let { Reading("ESPHome Version", it) }
            )
            return SmartDevice("esphome-telemetry:$node", DeviceKind.SENSOR, label(node), lastSeen = now, readings = readings)
        }
        val (node, value) = reading(topic, raw) ?: return null
        if (node in setOf("air-purifier", "geo-lamp", "projector-h801")) return null
        return SmartDevice("esphome-telemetry:$node", DeviceKind.SENSOR, label(node), lastSeen = now, readings = listOf(value))
    }

    private fun reading(topic: String, raw: String): Pair<String, Reading>? {
        val m = telemetry.matchEntire(topic) ?: return null
        if (raw.isBlank() || raw.length > 512) return null
        val node = m.groupValues[1]
        val entity = m.groupValues[3].removePrefix(node.replace('-', '_') + "_")
        if (entity.contains(Regex("password|secret|token|credential|api_key", RegexOption.IGNORE_CASE))) return null
        val number = raw.toDoubleOrNull()?.takeIf { it.isFinite() }
        val value = when {
            m.groupValues[2] == "binary_sensor" -> power(raw)?.let { if (it) "On" else "Off" } ?: return null
            m.groupValues[2] == "text_sensor" -> raw
            number == null -> return null
            entity.endsWith("temperature") -> "%.1f°F".format(Locale.US, number * 9 / 5 + 32)
            entity.endsWith("humidity") -> "$raw%"
            entity.endsWith("pressure") -> "$raw hPa"
            entity.endsWith("gas_resistance") -> "$raw Ω"
            entity.endsWith("rssi") -> "$raw dBm"
            entity == "uptime" -> "$raw s"
            else -> raw
        }
        val title = when (entity) {
            "bme680_temperature" -> "Temperature"
            "bme680_humidity" -> "Humidity"
            "bme680_pressure" -> "Pressure"
            "bme680_gas_resistance" -> "Gas resistance"
            else -> label(entity)
        }
        return node to Reading(title, value)
    }

    fun effectPayload(effect: String): String? =
        effect.takeIf { it in effects }?.let { JSONObject().put("state", "ON").put("effect", it).toString() }
}
