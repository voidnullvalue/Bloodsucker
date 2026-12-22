package com.bloodsucker.home.data

import com.bloodsucker.home.model.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

object GatewayControls {
    private const val BASE = "http://192.168.88.14:8080"

    private val nodePattern = Regex("[a-z0-9-]{1,63}")
    private val standard = Regex("^([a-z0-9-]{1,63})/(light|switch|number|select|text|fan|ledfx)(?:/[a-zA-Z0-9_-]+)?/state$")
    private val buttonPattern = Regex("^([a-z0-9-]{1,63})/button/([a-z0-9_]{1,63})/command$")
    private val secret = Regex("password|secret|token|credential|api_key", RegexOption.IGNORE_CASE)
    internal data class Catalog(val effects: List<String>, val buttons: List<String>)
    private data class Cached(val value: Catalog, val at: Long)
    private val cache = mutableMapOf<String, Cached>()
    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else
        (0 until a.length()).mapNotNull { a.opt(it) as? String }.filter { it.isNotBlank() && it.length <= 128 }.distinct().take(512)
    private fun get(path: String): String {
        val c = URI("$BASE$path").toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 2500
        return try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
    }
    private fun catalog(node: String): Catalog {
        val now = System.nanoTime() / 1_000_000L
        synchronized(cache) { cache[node]?.let { if (now - it.at < 120_000) return it.value } }
        val fresh = runCatching {
            val obj = JSONObject(get("/api/esphome-meta?device=$node"))
            Catalog(strings(obj.optJSONArray("effects")), strings(obj.optJSONArray("buttons")))
        }.getOrNull()
        return synchronized(cache) {
            val value = fresh ?: cache[node]?.value ?: Catalog(emptyList(), emptyList())
            cache[node] = Cached(value, now)
            value
        }
    }
    internal fun maintenanceTopic(topic: String) = buttonPattern.matches(topic) && !secret.containsMatchIn(topic)
    internal fun nativeMaintenance(d: SmartDevice) = d.kind == DeviceKind.CONTROL && d.controlType == "button" &&
        d.stateTopic.startsWith(EsphomeDiscovery.PREFIX) && maintenanceTopic(d.stateTopic)
    fun fetch(onInitial: (List<SmartDevice>) -> Unit = {}): List<SmartDevice> = runCatching {
        enrich(get("/api/topics"), ::catalog, onInitial)
    }.getOrDefault(emptyList())

    internal fun enrich(
        raw: String,
        metadata: (String) -> Catalog,
        onInitial: (List<SmartDevice>) -> Unit = {}
    ): List<SmartDevice> {
        val controls = parse(raw)
        val array = JSONArray(raw)
        val nodes = linkedSetOf<String>()
        val availability = mutableMapOf<String, Boolean>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val topic = obj.optString("topic")
            if (topic.startsWith("esphome/discover/")) topic.substringAfterLast('/').takeIf { nodePattern.matches(it) }?.let(nodes::add)
            if (obj.optBoolean("writable")) standard.matchEntire(topic)?.groupValues?.get(1)?.let(nodes::add)
            if (topic.endsWith("/status")) EsphomeLight.parseAvailability(obj.optString("value"))?.let { availability[topic.substringBefore('/')] = it }
        }
        // Availability comes from the same topic snapshot as the controls,
        // so the early list never briefly makes a known-offline node writable.
        val initial = controls.map { d ->
            if (d.kind != DeviceKind.CONTROL) d else
                d.copy(online = availability[d.stateTopic.substringBefore('/')] ?: d.online)
        }
        onInitial(initial)
        val catalogs = nodes.take(48).associateWith(metadata)
        val counts = initial.filter { it.controlType == "light" }.groupingBy { it.stateTopic.substringBefore('/') }.eachCount()
        val enriched = initial.map { d ->
            if (d.kind != DeviceKind.CONTROL) d else {
                val node = d.stateTopic.substringBefore('/')
                val effects = if (d.controlType == "light" && counts[node] == 1) catalogs[node]?.effects.orEmpty() else emptyList()
                d.copy(controlOptions = (d.controlOptions + effects).distinct())
            }
        }
        val buttons = catalogs.flatMap { (node, meta) ->
            if (node == "projector-h801" || node == "geo-lamp") emptyList()
            else meta.buttons.mapNotNull { label ->
                val slug = label.lowercase(java.util.Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
                val topic = "$node/button/$slug/command"
                if (!maintenanceTopic(topic)) null else SmartDevice("control:$topic", DeviceKind.CONTROL, label,
                    online = availability[node] ?: true, controlType = "button", stateTopic = topic, commandTopic = topic)
            }
        }
        return (enriched + buttons).distinctBy { it.key }
    }
    internal fun parse(json: String): List<SmartDevice> {
        val array = JSONArray(json)
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                if (!item.optBoolean("writable")) continue
                val topic = item.optString("topic"); val type = item.optString("control")
                // Native MQTT devices own their exact topics. Never create a
                // generic light/control alias for them, and never let a stale
                // gateway snapshot shadow the native device.
                if (topic in EsphomeLight.topics) continue
                if (topic in ProjectorH801.topics || EsphomeDiscovery.owns(topic)) continue
                if (type == "wled") {
                    val id = topic.split('/').getOrNull(1)?.takeIf { it.matches(Regex("[0-9a-fA-F]{6}")) } ?: continue
                    add(SmartDevice(
                        key = "wled:${id.uppercase()}", kind = DeviceKind.WLED,
                        name = item.optString("name").ifBlank { "WLED ${id.uppercase()}" },
                        online = item.optString("value").equals("online", true),
                        lastSeen = item.optLong("last_seen") * 1000
                    ))
                    continue
                }
                if (type.isBlank() || type in setOf("percent", "trigger") || item.optString("id").startsWith("switch-")) continue
                if (secret.containsMatchIn(topic)) continue
                val cmd = item.optString("command_topic")
                val domain = standard.matchEntire(topic)?.groupValues?.get(2)
                val options = strings(item.optJSONArray("options"))
                val direct = domain == type && type in setOf("select", "text") && cmd == topic.removeSuffix("/state") + "/command" &&
                    !secret.containsMatchIn(cmd) && (type != "select" || options.isNotEmpty())
                if (type in setOf("select", "text") && !direct) continue
                val raw = item.optString("value")
                val obj = runCatching { JSONObject(raw) }.getOrNull()
                val scalar = obj?.opt("value")?.toString() ?: raw
                val power = when (type) {
                    "switch", "scroll-power" -> EsphomeDiscovery.power(scalar) ?: when (scalar) { "1" -> true; "0" -> false; else -> null }
                    "light", "rtx2070" -> EsphomeDiscovery.power(obj?.optString("state") ?: raw)
                    else -> null
                }
                val numeric = when {
                    type in setOf("light", "rtx2070") -> obj?.optDouble("brightness")?.takeIf { it.isFinite() && it in 0.0..255.0 }
                    type == "number" || type.contains("brightness") || type.contains("speed") -> scalar.toDoubleOrNull()
                    else -> null
                }
                val color = obj?.optJSONObject("color")?.let { c -> if (c.has("r")) "#%02X%02X%02X".format(c.optInt("r"), c.optInt("g"), c.optInt("b")) else null }
                    ?: scalar.takeIf { type.contains("color") && it.matches(Regex("#[0-9a-fA-F]{6}")) }
                add(SmartDevice(
                    key = "control:$topic", kind = DeviceKind.CONTROL,
                    name = item.optString("name").ifBlank { pretty(topic) },
                    room = if (topic.matches(Regex("^[^/]+/(light|switch|number|fan|select|button)/[^/]+/state$"))) EsphomeDiscovery.label(topic.substringBefore('/')) else "",
                    lastSeen = item.optLong("last_seen") * 1000,
                    readings = listOf(Reading("Value", if (type == "light") obj?.optString("state", raw) ?: raw else scalar)),
                    power = power, level = numeric?.toInt(), color = color, controlType = type,
                    stateTopic = topic, numericValue = numeric, commandTopic = cmd, directMqtt = direct,
                    controlOptions = options + if (type == "rtx2070") listOf("Static", "Breathing", "Flashing", "Spectrum Cycle") else emptyList(),
                    effect = obj?.optString("effect")?.takeIf { it.isNotBlank() },
                    minimum = item.optDouble("min", Double.NaN).takeIf { it.isFinite() },
                    maximum = item.optDouble("max", Double.NaN).takeIf { it.isFinite() },
                    step = item.optDouble("step", Double.NaN).takeIf { it.isFinite() && it > 0 }
                ))
            }
        }
    }

    internal fun directPayload(d: SmartDevice, value: String): String? {
        val domain = standard.matchEntire(d.stateTopic)?.groupValues?.get(2)
        if (!d.directMqtt || domain != d.controlType || d.commandTopic != d.stateTopic.removeSuffix("/state") + "/command" ||
            secret.containsMatchIn(d.commandTopic)) return null
        return when (d.controlType) {
            "select" -> value.takeIf { it in d.controlOptions }
            "text" -> value.takeIf { it.length <= 240 && it.none { c -> c.code < 32 } }
            else -> null
        }
    }
    fun send(topic: String, value: String): Boolean = runCatching {
        val q = "topic=${URLEncoder.encode(topic, "UTF-8")}&value=${URLEncoder.encode(value, "UTF-8")}"
        val c = URI("$BASE/api/control?$q").toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 3_000; c.readTimeout = 5_000
        try { c.inputStream.bufferedReader().use { JSONObject(it.readText()).optBoolean("ok") } } finally { c.disconnect() }
    }.getOrDefault(false)

    private fun pretty(topic: String) = topic.trim('/').split('/').filterNot { it in setOf("state", "switch", "light", "number") }
        .joinToString(" · ") { it.replace('_', ' ').replaceFirstChar(Char::uppercase) }
}
