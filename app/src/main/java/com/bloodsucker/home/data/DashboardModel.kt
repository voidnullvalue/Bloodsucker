package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal enum class DashboardFilter(val title: String) {
    ALL("All"), PINNED("Pinned"), LIGHTS("Lights"), CLIMATE("Climate"), OTHER("Other"), HIDDEN("Hidden")
}

internal data class DashboardGroup(
    val key: String,
    val name: String,
    val room: String,
    val members: List<SmartDevice>,
    val pinned: Boolean,
    val hidden: Boolean
) {
    val primary: SmartDevice get() = members.firstOrNull { it.kind in setOf(DeviceKind.ESPHOME, DeviceKind.PROJECTOR, DeviceKind.SPOOBOOLA, DeviceKind.WLED, DeviceKind.KASA, DeviceKind.MATTER, DeviceKind.WAKE, DeviceKind.SWITCH) }
        ?: members.firstOrNull { it.controlType == "light" }
        ?: members.firstOrNull { it.kind == DeviceKind.SENSOR }
        ?: members.first()
    val controls = members.filter { it.kind == DeviceKind.CONTROL }
    val readings = members.filter { it.kind != DeviceKind.CONTROL }.flatMap { it.readings }.distinctBy { it.label }
    val lights get() = members.any { it.kind in setOf(DeviceKind.WLED, DeviceKind.KASA, DeviceKind.ESPHOME, DeviceKind.PROJECTOR, DeviceKind.SPOOBOOLA) || it.controlType in setOf("light", "rtx2070") }
    val climate get() = members.any { it.kind in setOf(DeviceKind.GOVEE, DeviceKind.WEATHER) } ||
        readings.any { r -> DashboardModel.environmental(r.label) }
    val powerDevice: SmartDevice? get() {
        val p = primary
        if (p.kind in setOf(DeviceKind.WLED, DeviceKind.KASA, DeviceKind.ESPHOME, DeviceKind.MATTER, DeviceKind.SWITCH)) return p
        val lights = controls.filter { it.controlType in setOf("light", "rtx2070") }
        return lights.singleOrNull() ?: controls.singleOrNull { controls.size == 1 && it.controlType in setOf("switch", "scroll-power", "fan") }
    }
    fun reportedPower(): Boolean? = powerDevice?.let { it.power ?: if (it.kind == DeviceKind.WLED) it.level?.let { level -> level > 0 } else null }
}

/** Presentation-thread cache: retain unchanged group identities for Compose skipping. */
internal class DashboardGroupCache {
    private var previousDevices: List<SmartDevice>? = null
    private var previousPreferences: DashboardPreferences? = null
    private var previousGroups: List<DashboardGroup> = emptyList()

    fun groups(devices: List<SmartDevice>, prefs: DashboardPreferences): List<DashboardGroup> {
        if (devices === previousDevices && prefs == previousPreferences) return previousGroups
        val oldByKey = previousGroups.associateBy { it.key }
        val next = DashboardModel.groups(devices, prefs).map { group ->
            oldByKey[group.key]?.takeIf { it == group } ?: group
        }
        previousDevices = devices
        previousPreferences = prefs
        if (next != previousGroups) previousGroups = next
        return previousGroups
    }
}

internal data class QuickChoice(val id: String, val label: String)

internal object DashboardModel {
    private val nodeTopic = Regex("^([a-zA-Z0-9_-]+)/(light|switch|number|select|text|fan|button|ledfx)(?:/[a-zA-Z0-9_-]+)?/(state|command)$")
    fun groupKey(device: SmartDevice): String {
        if (device.key.startsWith("esphome-telemetry:")) return "esphome:" + device.key.substringAfter(':')
        if (device.kind == DeviceKind.CONTROL) {
            val node = nodeTopic.matchEntire(device.stateTopic)?.groupValues?.get(1)
            if (node != null) return if (node == "projector-h801") ProjectorH801.KEY else "esphome:$node"
            if (device.stateTopic.startsWith("/flexipanel/")) return "group:flexipanel"
            if (device.stateTopic.startsWith("/wled/scroll/")) return "group:scroll-display"
        }
        return device.key
    }

    fun legacyGroupKey(key: String): String = when {
        key.startsWith("esphome-telemetry:") -> "esphome:" + key.substringAfter(':')
        key.startsWith("control:") -> groupKey(SmartDevice(key, DeviceKind.CONTROL, key, stateTopic = key.removePrefix("control:")))
        else -> key
    }
    fun groups(devices: List<SmartDevice>, prefs: DashboardPreferences): List<DashboardGroup> {
        val rank = prefs.order.withIndex().associate { it.value to it.index }
        return devices.groupBy(::groupKey).map { (key, members) ->
            val native = members.firstOrNull { it.key == key }
            val telemetry = members.firstOrNull { it.key.startsWith("esphome-telemetry:") }
            val fallback = when {
                key == "group:flexipanel" -> "Flexipanel"
                key == "group:scroll-display" -> "Scrolling display"
                key.startsWith("esphome:") -> EsphomeDiscovery.label(key.substringAfter(':'))
                else -> members.first().name
            }
            DashboardGroup(key, prefs.names[key] ?: native?.name ?: telemetry?.name ?: fallback,
                prefs.rooms[key] ?: native?.room ?: telemetry?.room ?: "",
                members, prefs.pinned[key] ?: members.any { it.favorite }, key in prefs.hidden)
        }.sortedBy { rank[it.key] ?: Int.MAX_VALUE }
    }

    fun environmental(label: String): Boolean {
        val l = label.lowercase(Locale.ROOT)
        return listOf("temperature", "humidity", "pressure", "gas resistance", "air quality", "co2", "pm2", "moisture", "illuminance", "motion", "occupancy").any { it in l } &&
            !listOf("cpu", "chip", "internal", "processor").any { it in l }
    }

    fun diagnostic(label: String): Boolean {
        val l = label.lowercase(Locale.ROOT)
        return listOf("rssi", "signal", "uptime", "heap", "mac address", "ip address", "ssid", "version", "reset reason", "loop time", "loop execution").any { it in l }
    }

    fun matches(group: DashboardGroup, filter: DashboardFilter): Boolean = when (filter) {
        DashboardFilter.HIDDEN -> group.hidden
        DashboardFilter.ALL -> !group.hidden
        DashboardFilter.PINNED -> group.pinned && !group.hidden
        DashboardFilter.LIGHTS -> group.lights && !group.hidden
        DashboardFilter.CLIMATE -> group.climate && !group.hidden
        DashboardFilter.OTHER -> !group.lights && !group.climate && !group.hidden
    }

    /** Preserve saved positions for absent devices and append newly discovered groups. */
    fun reorder(saved: List<String>, orderedVisible: List<String>): List<String> {
        val visible = orderedVisible.distinct()
        val set = visible.toSet()
        val slots = saved.distinct().toMutableList()
        slots.addAll(visible.filterNot { it in slots })
        val iterator = visible.iterator()
        return slots.map { if (it in set) iterator.next() else it }
    }

    fun quickChoices(group: DashboardGroup): List<QuickChoice> {
        val p = group.primary
        return when {
            p.kind == DeviceKind.WLED -> p.wledControls?.presets.orEmpty().filter { it.value in 1..250 }.map { QuickChoice("preset:${it.value}", it.name) }
            EsphomeDiscovery.isAir(p) -> listOf(QuickChoice("live", "LedFx")) + EsphomeDiscovery.effects.map { QuickChoice("effect:$it", it) }
            EsphomeLight.isGeoDevice(p) -> EsphomeLight.effects.map { QuickChoice("effect:$it", it) }
            p.kind == DeviceKind.SPOOBOOLA -> listOf(QuickChoice("spoo:off", "All off"), QuickChoice("spoo:random", "Random"))
            p.kind == DeviceKind.PROJECTOR -> listOf(QuickChoice("all-off", "All off"), QuickChoice("streaming", "LedFx"))
            p.kind == DeviceKind.WAKE -> listOf(QuickChoice("wake", "Wake"))
            p.kind == DeviceKind.KASA -> (1..4).map { QuickChoice("kasa:$it", "Preset $it") }
            else -> group.controls.filter { it.controlType == "light" && it.controlOptions.isNotEmpty() }.flatMap { d ->
                d.controlOptions.map { QuickChoice("generic-effect:${d.key}:$it", it) }
            }
        }
    }

    fun search(group: DashboardGroup, query: String): Boolean {
        val words = normalize(query).split(' ').filter(String::isNotBlank)
        val groupText = normalize(group.name + " " + group.room + " " + group.key)
        return words.all { word -> word in groupText || DeviceSearch.filter(group.members, word).isNotEmpty() }
    }

    private fun normalize(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ")
}

internal object DashboardStorage {
    fun decode(raw: String?): DashboardPreferences = runCatching {
        val j = JSONObject(raw ?: "{}")
        fun strings(name: String): List<String> {
            val a = j.optJSONArray(name) ?: JSONArray()
            return (0 until a.length()).mapNotNull { a.opt(it) as? String }.filter(String::isNotBlank).distinct()
        }
        fun map(name: String): Map<String, String> {
            val a = j.optJSONObject(name) ?: JSONObject()
            return a.keys().asSequence().mapNotNull { k -> (a.opt(k) as? String)?.let { k to it } }.toMap()
        }
        val pins = j.optJSONObject("pinned") ?: JSONObject()
        DashboardPreferences(strings("order"), strings("hidden").toSet(),
            pins.keys().asSequence().mapNotNull { k -> (pins.opt(k) as? Boolean)?.let { k to it } }.toMap(),
            map("names"), map("rooms"), map("quick"), j.optBoolean("showWeather", true))
    }.getOrDefault(DashboardPreferences())

    fun encode(p: DashboardPreferences): String = JSONObject()
        .put("order", JSONArray(p.order)).put("hidden", JSONArray(p.hidden.toList()))
        .put("pinned", JSONObject(p.pinned)).put("names", JSONObject(p.names))
        .put("rooms", JSONObject(p.rooms)).put("quick", JSONObject(p.quick))
        .put("showWeather", p.showWeather).toString()
}
