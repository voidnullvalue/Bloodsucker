package com.bloodsucker.home.data

import com.bloodsucker.home.model.DeviceKind
import com.bloodsucker.home.model.ProjectorLight
import com.bloodsucker.home.model.ProjectorMode
import com.bloodsucker.home.model.ProjectorState
import com.bloodsucker.home.model.RgbColor
import com.bloodsucker.home.model.SmartDevice
import org.json.JSONObject

/**
 * Explicit MQTT contract for the single H801 projector. The firmware owns the
 * E1.31/LedFx universes and all motor minimum/boost/smoothing behaviour; this
 * parser and the repository only report what the firmware publishes and send
 * the small native command payloads below.
 *
 * Command topics are never treated as state and are never retained. Any
 * command is a native command and therefore interrupts E1.31 output in the
 * firmware; all the app does is serialize the writes it initiates.
 */
object ProjectorH801 {
    const val KEY = "projector:h801"
    const val NAME = "Projector H801"
    const val PREFIX = "projector-h801/"

    const val RGB_STATE_TOPIC = PREFIX + "light/projector_rgb/state"
    const val RGB_COMMAND_TOPIC = PREFIX + "light/projector_rgb/command"
    const val WHITE_STATE_TOPIC = PREFIX + "light/projector_white/state"
    const val WHITE_COMMAND_TOPIC = PREFIX + "light/projector_white/command"
    const val MOTOR_STATE_TOPIC = PREFIX + "fan/projector_motor/state"
    const val MOTOR_COMMAND_TOPIC = PREFIX + "fan/projector_motor/command"
    const val MOTOR_SPEED_STATE_TOPIC = PREFIX + "fan/projector_motor/speed_level/state"
    const val MOTOR_SPEED_COMMAND_TOPIC = PREFIX + "fan/projector_motor/speed_level/command"
    const val MODE_STATE_TOPIC = PREFIX + "select/control_mode/state"
    const val MODE_COMMAND_TOPIC = PREFIX + "select/control_mode/command"
    const val STATUS_TOPIC = PREFIX + "status"

    /** State and availability topics subscribed explicitly before the wildcard. */
    val prioritySubscriptions: List<String> = listOf(
        RGB_STATE_TOPIC,
        WHITE_STATE_TOPIC,
        MOTOR_STATE_TOPIC,
        MOTOR_SPEED_STATE_TOPIC,
        MODE_STATE_TOPIC,
        STATUS_TOPIC
    )

    val commandTopics: Set<String> = setOf(
        RGB_COMMAND_TOPIC,
        WHITE_COMMAND_TOPIC,
        MOTOR_COMMAND_TOPIC,
        MOTOR_SPEED_COMMAND_TOPIC,
        MODE_COMMAND_TOPIC
    )

    /** Every topic owned by this device, used to stop gateway/control duplicates. */
    val topics: Set<String> = prioritySubscriptions.toSet() + commandTopics

    fun isProjectorDevice(device: SmartDevice): Boolean =
        device.key == KEY && device.kind == DeviceKind.PROJECTOR

    /**
     * Returns null for a topic this device does not own. A non-null result with
     * [ProjectorParse.values] == null means an owned topic was recognized but
     * carried no valid documented field; the previous state must be preserved.
     */
    fun parseTopic(topic: String, payload: String): ProjectorParse? {
        val raw = payload.trim()
        return when (topic) {
            RGB_STATE_TOPIC -> ProjectorParse(parseLight(raw)?.let { ProjectorValues(rgb = it) })
            WHITE_STATE_TOPIC -> ProjectorParse(parseLight(raw)?.let { ProjectorValues(white = it) })
            MOTOR_STATE_TOPIC -> ProjectorParse(parseFanPower(raw)?.let { ProjectorValues(motorPower = it) })
            MOTOR_SPEED_STATE_TOPIC -> ProjectorParse(parseSpeed(raw))
            MODE_STATE_TOPIC -> ProjectorParse(parseMode(raw)?.let { ProjectorValues(mode = it) })
            STATUS_TOPIC -> ProjectorParse(parseAvailability(raw)?.let { ProjectorValues(availability = it) })
            in commandTopics -> ProjectorParse(null)
            else -> null
        }
    }

    fun newDevice(values: ProjectorValues, now: Long): SmartDevice = SmartDevice(
        key = KEY,
        kind = DeviceKind.PROJECTOR,
        name = NAME,
        online = values.availability ?: true,
        lastSeen = now,
        explicitAvailability = values.availability != null,
        projector = values.toState()
    )

    /** JSON light state. Missing/invalid fields are left null and survive a merge. */
    internal fun parseLight(raw: String): ProjectorLightValues? {
        if (raw.isEmpty()) return null
        when (raw.uppercase()) {
            "ON" -> return ProjectorLightValues(power = true)
            "OFF" -> return ProjectorLightValues(power = false)
        }
        if (!raw.startsWith("{")) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        var changed = false
        var power: Boolean? = null
        var brightness: Int? = null
        var color: RgbColor? = null

        if (obj.has("state")) {
            val state = obj.opt("state")
            if (state is String) when (state.trim().uppercase()) {
                "ON" -> { power = true; changed = true }
                "OFF" -> { power = false; changed = true }
            }
        }
        if (obj.has("brightness")) {
            val parsed = jsonInt(obj.opt("brightness"))
            if (parsed != null && parsed in 0..255) { brightness = parsed; changed = true }
        }
        if (obj.has("color")) {
            val parsed = parseColor(obj.opt("color"))
            if (parsed != null) { color = parsed; changed = true }
        }
        return if (changed) ProjectorLightValues(power, brightness, color) else null
    }

    private fun parseColor(value: Any?): RgbColor? {
        if (value !is JSONObject) return null
        val red = jsonInt(value.opt("r"))?.takeIf { it in 0..255 } ?: return null
        val green = jsonInt(value.opt("g"))?.takeIf { it in 0..255 } ?: return null
        val blue = jsonInt(value.opt("b"))?.takeIf { it in 0..255 } ?: return null
        return RgbColor(red, green, blue)
    }

    private fun parseFanPower(raw: String): Boolean? {
        if (raw.isEmpty()) return null
        when (raw.uppercase()) {
            "ON" -> return true
            "OFF" -> return false
        }
        if (!raw.startsWith("{")) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val state = obj.opt("state") as? String ?: return null
        return when (state.trim().uppercase()) {
            "ON" -> true
            "OFF" -> false
            else -> null
        }
    }

    /**
     * Speed state accepts the firmware's numeric speed or a JSON speed_level
     * object. Zero is reported as the motor being off; commands never send 0.
     */
    internal fun parseSpeed(raw: String): ProjectorValues? {
        val numeric = raw.toIntOrNull()?.takeIf { it in 0..100 }
            ?: if (raw.startsWith("{")) {
                val obj = runCatching { JSONObject(raw) }.getOrNull()
                obj?.let {
                    listOf("speed_level", "speed", "value", "level")
                        .firstNotNullOfOrNull { key -> jsonInt(it.opt(key))?.takeIf { value -> value in 0..100 } }
                }
            } else null
        return numeric?.let { ProjectorValues(motorSpeed = it, motorPower = if (it == 0) false else null) }
    }

    private fun parseMode(raw: String): ProjectorMode? =
        ProjectorMode.entries.firstOrNull { it.wireValue.equals(raw, ignoreCase = true) }

    /** Returns null for a malformed availability payload so prior availability survives. */
    internal fun parseAvailability(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "online" -> true
        "offline" -> false
        else -> null
    }

    fun rgbPowerCommand(on: Boolean): String = """{"state":"${if (on) "ON" else "OFF"}"}"""

    fun rgbBrightnessCommand(brightness: Int): String? = brightness.takeIf { it in 0..255 }
        ?.let { """{"state":"ON","brightness":$it}""" }

    fun rgbColorCommand(red: Int, green: Int, blue: Int): String? =
        if (red in 0..255 && green in 0..255 && blue in 0..255)
            """{"state":"ON","color":{"r":$red,"g":$green,"b":$blue}}"""
        else null

    fun whitePowerCommand(on: Boolean): String = """{"state":"${if (on) "ON" else "OFF"}"}"""

    fun whiteBrightnessCommand(brightness: Int): String? = brightness.takeIf { it in 0..255 }
        ?.let { """{"state":"ON","brightness":$it}""" }

    /** ESPHome fan power accepts the plain ON/OFF payload, not a JSON object. */
    fun motorPowerCommand(on: Boolean): String = if (on) "ON" else "OFF"

    /** Speed is a plain 1..100 value. Motor off is a separate ON/OFF command. */
    fun motorSpeedCommand(speed: Int): String? = speed.takeIf { it in 1..100 }?.toString()

    /** Immediate native light off for all-off; transition 0 avoids a fade. */
    fun allOffLightCommand(): String = """{"state":"OFF","transition":0}"""

    fun modeCommand(mode: ProjectorMode): String = mode.wireValue

    /** Manual control still runs through the native ESPHome firmware. */
    fun owner(mode: ProjectorMode?): String = when (mode) {
        ProjectorMode.MANUAL -> "This app / native ESPHome (Manual)"
        ProjectorMode.STREAMING -> "LedFx / E1.31 stream"
        null -> "Not reported"
    }

    private fun jsonInt(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        else -> null
    }
}

data class ProjectorParse(val values: ProjectorValues?)

data class ProjectorValues(
    val rgb: ProjectorLightValues? = null,
    val white: ProjectorLightValues? = null,
    val motorPower: Boolean? = null,
    val motorSpeed: Int? = null,
    val mode: ProjectorMode? = null,
    val availability: Boolean? = null
) {
    fun toState(): ProjectorState = ProjectorState(
        rgb = rgb?.let { ProjectorLight(it.power, it.brightness, it.color) } ?: ProjectorLight(),
        white = white?.let { ProjectorLight(it.power, it.brightness, it.color) } ?: ProjectorLight(),
        motorPower = motorPower,
        motorSpeed = motorSpeed,
        mode = mode
    )
}

data class ProjectorLightValues(
    val power: Boolean? = null,
    val brightness: Int? = null,
    val color: RgbColor? = null
)
