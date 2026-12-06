package com.bloodsucker.home.data

import com.bloodsucker.home.model.SmartDevice
import org.json.JSONArray

/** A device's stable identity, not live telemetry, determines its position. */
internal object DeviceOrdering {
    fun decode(raw: String?): List<String> = runCatching {
        val array = JSONArray(raw ?: "[]")
        (0 until array.length()).mapNotNull { array.opt(it) as? String }.filter { it.isNotBlank() }.distinct()
    }.getOrDefault(emptyList())

    fun encode(keys: List<String>): String = JSONArray(keys).toString()

    fun sort(devices: List<SmartDevice>, saved: List<String>): List<SmartDevice> {
        val rank = saved.withIndex().associate { it.value to it.index }
        return devices.sortedWith(compareBy<SmartDevice> { rank[it.key] ?: Int.MAX_VALUE }
            .thenByDescending { it.favorite }.thenBy { it.key })
    }

    /** Keep temporarily absent devices in their saved slots; swap visible neighbours. */
    fun move(devices: List<SmartDevice>, saved: List<String>, key: String, direction: Int): List<String> {
        if (direction != -1 && direction != 1) return saved
        val visible = sort(devices, saved).map { it.key }
        val index = visible.indexOf(key)
        if (index < 0) return saved
        val other = visible.getOrNull(index + direction) ?: return saved
        val order = (saved + visible).distinct().toMutableList()
        val from = order.indexOf(key)
        val to = order.indexOf(other)
        order[from] = other
        order[to] = key
        return order
    }
}
