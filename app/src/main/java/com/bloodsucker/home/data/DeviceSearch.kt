package com.bloodsucker.home.data

import com.bloodsucker.home.model.SmartDevice
import java.util.Locale

/** Global search over device identities and capabilities, preserving input order. */
internal object DeviceSearch {
    private fun normalized(value: String): String = value.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    fun filter(devices: List<SmartDevice>, query: String): List<SmartDevice> {
        val terms = normalized(query).split(' ').filter { it.isNotBlank() }
        if (terms.isEmpty()) return devices
        return devices.filter { device ->
            val fields = buildList {
                add(device.name)
                add(device.room)
                add(device.key)
                add(device.kind.name)
                add(device.controlType)
                add(device.stateTopic)
                add(device.detail)
                addAll(device.controlOptions)
                addAll(device.readings.map { it.label })
                addAll(device.wledControls?.effects.orEmpty().map { it.name })
                addAll(device.wledControls?.palettes.orEmpty().map { it.name })
                addAll(device.wledControls?.presets.orEmpty().map { it.name })
                if (EsphomeDiscovery.isAir(device)) {
                    add("ESPHome LED light RGB brightness LedFx E1.31")
                    addAll(EsphomeDiscovery.effects)
                }
                if (EsphomeLight.isGeoDevice(device)) {
                    add("ESPHome light brightness")
                    addAll(EsphomeLight.effects)
                }
                if (device.kind == com.bloodsucker.home.model.DeviceKind.PROJECTOR) {
                    add("ESPHome RGB white motor speed LedFx E1.31")
                }
            }.joinToString(" ") { normalized(it) }
            terms.all { it in fields }
        }
    }
}
