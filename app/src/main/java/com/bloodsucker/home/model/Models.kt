package com.bloodsucker.home.model

enum class ConnectionState { CONNECTING, CONNECTED }
enum class DeviceKind { WLED, KASA, GOVEE, MATTER, SWITCH, WEATHER, SENSOR, WAKE, CONTROL, ESPHOME, PROJECTOR, SPOOBOOLA, GARAGE_DOOR }

enum class ProjectorMode(val wireValue: String) {
    MANUAL("Manual"),
    STREAMING("Streaming")
}

data class RgbColor(val red: Int, val green: Int, val blue: Int) {
    fun toHex(): String = "#%02X%02X%02X".format(red, green, blue)
}

data class ProjectorLight(
    val power: Boolean? = null,
    val brightness: Int? = null,
    val color: RgbColor? = null
)

/** Reported-only H801 projector state. A null field has not been reported. */
data class ProjectorState(
    val rgb: ProjectorLight = ProjectorLight(),
    val white: ProjectorLight = ProjectorLight(),
    val motorPower: Boolean? = null,
    val motorSpeed: Int? = null,
    val mode: ProjectorMode? = null
)

data class Reading(val label: String, val value: String)
data class NamedValue(val value: Int, val name: String)
data class WledControls(
    val effects: List<NamedValue> = emptyList(),
    val palettes: List<NamedValue> = emptyList(),
    val presets: List<NamedValue> = emptyList()
)

data class SmartDevice(
    val key: String,
    val kind: DeviceKind,
    val name: String,
    val room: String = "",
    val online: Boolean = true,
    val lastSeen: Long = System.currentTimeMillis(),
    val readings: List<Reading> = emptyList(),
    val power: Boolean? = null,
    val level: Int? = null,
    val color: String? = null,
    val hue: Int? = null,
    val saturation: Int? = null,
    val colorTemperatureKelvin: Int? = null,
    val favorite: Boolean = false,
    val supported: Boolean = true,
    val detail: String = "",
    val wledControls: WledControls? = null,
    val controlType: String = "",
    val stateTopic: String = "",
    val numericValue: Double? = null,
    val effect: String? = null,
    val explicitAvailability: Boolean = false,
    val garage: GarageState? = null,
    val projector: ProjectorState? = null,
    val liveMode: Boolean? = null,
    val controlOptions: List<String> = emptyList(),
    val commandTopic: String = "",
    val directMqtt: Boolean = false,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val step: Double? = null
)

data class Forecast(val index: Int, val date: String = "", val high: String = "", val low: String = "", val sunrise: String = "", val sunset: String = "")

data class DashboardPreferences(
    val order: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val pinned: Map<String, Boolean> = emptyMap(),
    val names: Map<String, String> = emptyMap(),
    val rooms: Map<String, String> = emptyMap(),
    val quick: Map<String, String> = emptyMap(),
    val showWeather: Boolean = true
)

data class AppState(
    val connection: ConnectionState = ConnectionState.CONNECTING,
    val brokerUri: String = "tcp://192.168.88.14:1883",
    val devices: List<SmartDevice> = emptyList(),
    val forecasts: List<Forecast> = emptyList(),
    val recognizedTopics: Int = 0,
    val ignoredTopics: Int = 0,
    val lastError: String? = null,
    val projectorAllOffPending: Boolean = false,
    val projectorLinkAvailable: Boolean = false,
    val dashboard: DashboardPreferences = DashboardPreferences()
)
