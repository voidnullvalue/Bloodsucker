package com.bloodsucker.home.data

import android.content.Context
import android.content.SharedPreferences
import com.bloodsucker.home.discovery.TopicDiscovery
import com.bloodsucker.home.model.*
import com.bloodsucker.home.mqtt.MqttClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal interface HomePreferences {
    fun getString(key: String, defaultValue: String?): String?
    fun getStringSet(key: String, defaultValue: Set<String>): Set<String>
    fun putString(key: String, value: String)
    fun putStringSet(key: String, values: Set<String>)
}

private class AndroidHomePreferences(private val prefs: SharedPreferences) : HomePreferences {
    override fun getString(key: String, defaultValue: String?) = prefs.getString(key, defaultValue)
    override fun getStringSet(key: String, defaultValue: Set<String>) = prefs.getStringSet(key, defaultValue)?.toSet() ?: defaultValue
    override fun putString(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun putStringSet(key: String, values: Set<String>) { prefs.edit().putStringSet(key, values).apply() }
}

internal interface HomeTransport {
    fun setListener(onConnection: (Boolean, String?) -> Unit, onMessage: (String, ByteArray, Boolean) -> Unit)
    fun connect(uriText: String, clientId: String)
    fun disconnect()
    /** Wake the persistent reconnect loop after a network transition. */
    fun reconnectNow() {}
    fun publish(topic: String, payload: String): Boolean
    /** Legacy transports complete synchronously; the MQTT transport overrides this with an IO write flush. */
    fun publishWithCompletion(topic: String, payload: String, onComplete: (Boolean) -> Unit): Boolean {
        val accepted = publish(topic, payload)
        if (accepted) onComplete(true)
        return accepted
    }
}

private class MqttHomeTransport(
    scope: CoroutineScope,
    subscriptions: List<String> = MqttClient.DEFAULT_SUBSCRIPTIONS
) : HomeTransport {
    private var onConnection: ((Boolean, String?) -> Unit)? = null
    private var onMessage: ((String, ByteArray, Boolean) -> Unit)? = null
    private val client = MqttClient(scope, { connected, error -> onConnection?.invoke(connected, error) }, { topic, bytes, retained -> onMessage?.invoke(topic, bytes, retained) }, subscriptions = subscriptions)

    override fun setListener(onConnection: (Boolean, String?) -> Unit, onMessage: (String, ByteArray, Boolean) -> Unit) {
        this.onConnection = onConnection; this.onMessage = onMessage
    }
    override fun connect(uriText: String, clientId: String) = client.connect(uriText, clientId)
    override fun disconnect() = client.disconnect()
    override fun reconnectNow() = client.reconnectNow()
    override fun publish(topic: String, payload: String) = client.publish(topic, payload)
    override fun publishWithCompletion(topic: String, payload: String, onComplete: (Boolean) -> Unit) =
        client.publishWithCompletion(topic, payload, onComplete)
}

class HomeRepository internal constructor(
    private val prefs: HomePreferences,
    transportFactory: (CoroutineScope) -> HomeTransport,
    private val gatewayFetch: ((List<SmartDevice>) -> Unit) -> List<SmartDevice>,
    private val wledFetch: (String) -> WledMetadata,
    autoStart: Boolean = true,
    private val clock: () -> Long = System::currentTimeMillis,
    private val projectorDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val projectorCoalesceWindowMs: Long = 120L,
    private val projectorBarrierTimeoutMs: Long = 5_000L,
    private val projectorPublishTimeoutMs: Long = 2_000L,
    /**
     * Dedicated single-purpose connection for the H801 projector. It subscribes
     * only to the exact H801 state/status topics, so the BLE bridge fan-out on
     * the wildcard `#` connection can never delay an H801 state report. Commands
     * are published on this connection too. When null the repository falls back
     * to the single wildcard transport (used by focused unit tests).
     */
    private val projectorTransportFactory: ((CoroutineScope) -> HomeTransport)? = null
) {
    constructor(context: Context) : this(
        AndroidHomePreferences(context.applicationContext.getSharedPreferences("bloodsucker", Context.MODE_PRIVATE)),
        { scope -> MqttHomeTransport(scope) },
        { onInitial -> GatewayControls.fetch(onInitial) },
        { id -> WledMetadataClient.fetch(id) },
        autoStart = true,
        projectorTransportFactory = { scope -> MqttHomeTransport(scope, ProjectorH801.prioritySubscriptions) }
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutable = MutableStateFlow(AppState(brokerUri = prefs.getString("broker", DEFAULT_BROKER) ?: DEFAULT_BROKER, dashboard = DashboardStorage.decode(prefs.getString("dashboard", null)).let { stored ->
        if (prefs.getString("dashboard", null) == null) stored.copy(order = DeviceOrdering.decode(prefs.getString("deviceOrder", null)).map(DashboardModel::legacyGroupKey).distinct()) else stored
    }))
    val state: StateFlow<AppState> = mutable.asStateFlow()
    private val clientId = prefs.getString("clientId", null) ?: "bloodsucker-android-${UUID.randomUUID()}".also { prefs.putString("clientId", it) }
    private val transport = transportFactory(scope).also { it.setListener(::connectionChanged, ::messageReceived) }
    // The projector owns a separate exact-topic connection so wildcard fan-out
    // cannot delay its state reports. Null keeps the legacy single transport.
    private val dedicatedProjectorTransport: HomeTransport? =
        projectorTransportFactory?.invoke(scope)?.also { it.setListener(::projectorConnectionChanged, ::projectorMessageReceived) }
    private val projectorTransport: HomeTransport get() = dedicatedProjectorTransport ?: transport
    @Volatile private var customDeviceOrder = DeviceOrdering.decode(prefs.getString("deviceOrder", null))
    private val metadataLoading = mutableSetOf<String>()
    private val metadataLastFetch = mutableMapOf<String, Long>()
    private val geoRevision = AtomicLong(0)
    private val connectionEpoch = AtomicLong(0)
    private var airAvailabilityEpoch = -1L
    private val spooboolaAvailabilityEpochs = mutableMapOf<String, Long>()
    private val spooboolaOfflineEpochs = mutableMapOf<String, Long>()
    private var airOfflineEpoch = -1L
    @Volatile private var geoOfflineEpoch = -1L
    @Volatile private var projectorOfflineEpoch = -1L
    // Projector availability/mode are valid only for the current projector
    // connection epoch; a reconnect never authorizes commands from stale state.
    private val projectorConnectionEpoch = AtomicLong(0)
    @Volatile private var projectConnected = false
    // Emits whenever projector-relevant state or connection changes, so the
    // all-off barrier is not tied to (and delayed by) the wildcard AppState.
    private val projectorRevision = MutableStateFlow(0L)
    // Commands may only use projector availability and mode observed on the
    // current projector connection; reconnect never authorizes from stale state.
    @Volatile private var projectorAvailabilityEpoch = -1L
    @Volatile private var projectorModeEpoch = -1L
    // Serializes the Geo optimistic command guard/commit with authoritative MQTT
    // merges, offline-epoch bookkeeping and connection transitions. Reentrant so
    // synchronous fake/legacy completions can run inside the enqueue call.
    private val stateLock = Any()
    @Volatile internal var geoCompletionCheckHook: (() -> Unit)? = null

    // Projector commands are reported-only: they are serialized in one worker
    // and never write device state. Slider keys coalesce to the newest value,
    // all-off invalidates every older command, and a disconnect drops the queue.
    private val projectorQueueLock = Any()
    private val projectorQueue = ArrayDeque<ProjectorQueuedCommand>()
    private val projectorWake = Channel<Unit>(Channel.CONFLATED)
    private val projectorGeneration = AtomicLong(0)
    private val projectorCoalesceToken = AtomicLong(0)
    private val projectorCoalesceTokens = mutableMapOf<String, Long>()
    @Volatile private var projectorAllOffPending = false

    init {
        scope.launch(projectorDispatcher) { projectorCommandLoop() }
        if (autoStart) {
            connect()
            scope.launch(Dispatchers.IO) { while (isActive) { loadGatewayControls(); delay(30_000) } }
        }
    }
    fun connect() {
        mutable.update { current ->
            if (current.connection == ConnectionState.CONNECTED) current
            else current.copy(connection = ConnectionState.CONNECTING, lastError = null)
        }
        val broker = state.value.brokerUri
        transport.connect(broker, clientId)
        dedicatedProjectorTransport?.connect(broker, "$clientId-h801")
    }
    /** Ensure the workers exist when the activity returns to the foreground. */
    fun ensureConnected() {
        val broker = state.value.brokerUri
        transport.connect(broker, clientId)
        dedicatedProjectorTransport?.connect(broker, "$clientId-h801")
    }
    /** A default-network transition invalidates existing TCP sockets. */
    fun onNetworkAvailable() {
        transport.reconnectNow()
        dedicatedProjectorTransport?.reconnectNow()
    }
    fun onNetworkLost() {
        transport.reconnectNow()
        dedicatedProjectorTransport?.reconnectNow()
    }
    fun disconnect() {
        transport.disconnect()
        dedicatedProjectorTransport?.disconnect()
    }
    fun setBroker(value: String) { val clean = value.trim(); if (!clean.startsWith("tcp://") && !clean.startsWith("ssl://") && !clean.startsWith("tls://")) return; prefs.putString("broker", clean); mutable.update { it.copy(brokerUri = clean, connection = ConnectionState.CONNECTING, lastError = null) }; connect() }
    fun toggleFavorite(key: String) { val set = prefs.getStringSet("favorites", emptySet()).toMutableSet(); if (!set.add(key)) set.remove(key); prefs.putStringSet("favorites", set); mutable.update { s -> s.copy(devices = s.devices.map { if (it.key == key) it.copy(favorite = key in set) else it }.sortedDevices()) } }
    fun moveDevice(key: String, direction: Int) = synchronized(stateLock) {
        val updated = DeviceOrdering.move(state.value.devices, customDeviceOrder, key, direction)
        if (updated != customDeviceOrder) {
            customDeviceOrder = updated
            prefs.putString("deviceOrder", DeviceOrdering.encode(updated))
            mutable.update { it.copy(devices = it.devices.sortedDevices()) }
        }
    }
    fun resetDeviceOrder() = synchronized(stateLock) {
        customDeviceOrder = emptyList()
        prefs.putString("deviceOrder", DeviceOrdering.encode(customDeviceOrder))
        mutable.update { it.copy(devices = it.devices.sortedDevices()) }
    }
    fun updateDashboard(transform: (DashboardPreferences) -> DashboardPreferences) = synchronized(stateLock) {
        val next = transform(state.value.dashboard)
        prefs.putString("dashboard", DashboardStorage.encode(next))
        mutable.update { it.copy(dashboard = next) }
    }
    fun setAlias(key: String, alias: String, room: String) { prefs.putString("alias:$key", alias.trim()); prefs.putString("room:$key", room.trim()); mutable.update { s -> s.copy(devices = s.devices.map { if (it.key == key) it.copy(name = alias.ifBlank { it.name }, room = room.trim()) else it }) } }

    fun setPower(device: SmartDevice, on: Boolean): Boolean {
        if (device.kind == DeviceKind.CONTROL) return setGeneric(device, if (on) "on" else "off")
        if (EsphomeDiscovery.isAir(device)) return publishAir(EsphomeDiscovery.COMMAND, EsphomeLight.powerPayload(on))
        if (device.kind == DeviceKind.ESPHOME) {
            return if (EsphomeLight.isGeoDevice(device)) {
                publishGeoCommand(EsphomeLight.powerPayload(on)) { it.copy(power = on) }
            } else false
        }
        val sent = when (device.kind) {
        DeviceKind.WLED -> publishValidated(wledTopic(device), if (on) "ON" else "OFF")
        DeviceKind.KASA -> publishValidated(kasaMqttTopic(device.key) + "/set", if (on) "ON" else "OFF")
        DeviceKind.SWITCH -> publishValidated("gateway/device/${device.key.substringAfter(':')}/switch/set", if (on) "on" else "off")
        DeviceKind.MATTER -> matterCommand(device, if (on) 1 else 0)
        DeviceKind.CONTROL -> setGeneric(device, if (on) "on" else "off")
        else -> false
        }
        mutable.update { current ->
            if (sent) current.copy(
                devices = current.devices.map { if (it.key == device.key) it.copy(power = on) else it },
                lastError = null
            ) else current.copy(lastError = "Control was not sent. Check the broker connection and try again.")
        }
        return sent
    }
    fun setLevel(device: SmartDevice, level: Int): Boolean {
        val normalized = level.coerceIn(0, 255)
        if (EsphomeDiscovery.isAir(device)) return EsphomeLight.brightnessPayload(level)?.let { publishAir(EsphomeDiscovery.COMMAND, it) } ?: false
        if (device.kind == DeviceKind.ESPHOME) {
            if (!EsphomeLight.isGeoDevice(device)) return false
            val payload = EsphomeLight.brightnessPayload(level) ?: return false
            return publishGeoCommand(payload) { it.copy(level = normalized, power = true) }
        }
        return when (device.kind) {
            DeviceKind.WLED -> publishValidated(wledTopic(device), normalized.toString())
            DeviceKind.KASA -> kasaBrightnessPayload(level)?.let { publishValidated(kasaMqttTopic(device.key) + "/feature/brightness/set", it) } ?: false
            DeviceKind.MATTER -> {
                val (node, endpoint) = device.key.removePrefix("matter:").split(':').map(String::toInt)
                if (node != 1 || endpoint != 1 || level !in 0..100) false else publishValidated("matter/rpc/request", JSONObject().put("id", "android-${UUID.randomUUID()}").put("operation", "write").put("node_id", node).put("endpoint", endpoint).put("cluster", 514).put("attribute", 2).put("value", level).toString())
            }
            DeviceKind.CONTROL -> setGeneric(device, level.toString())
            else -> false
        }
    }
    fun setEsphomePercent(device: SmartDevice, percent: Int): Boolean =
        if (EsphomeLight.isGeoDevice(device) || EsphomeDiscovery.isAir(device)) setLevel(device, EsphomeLight.percentToBrightness(percent)) else false
    fun setEsphomeEffect(device: SmartDevice, effect: String): Boolean {
        if (EsphomeDiscovery.isAir(device)) return EsphomeDiscovery.effectPayload(effect)?.let { publishAir(EsphomeDiscovery.COMMAND, it) } ?: false
        if (!EsphomeLight.isGeoDevice(device)) return false
        val payload = EsphomeLight.effectPayload(effect) ?: return false
        return publishGeoCommand(payload) { it.copy(effect = effect, power = true) }
    }

    fun setAirColor(device: SmartDevice, red: Int, green: Int, blue: Int): Boolean =
        EsphomeDiscovery.isAir(device) && (ProjectorH801.rgbColorCommand(red, green, blue)?.let { publishAir(EsphomeDiscovery.COMMAND, it) } ?: false)

    fun setAirLive(device: SmartDevice, enabled: Boolean): Boolean =
        EsphomeDiscovery.isAir(device) && publishAir(EsphomeDiscovery.LIVE_COMMAND, if (enabled) "ON" else "OFF")

    private fun publishAir(topic: String, payload: String): Boolean = synchronized(stateLock) {
        val current = state.value.devices.firstOrNull { EsphomeDiscovery.isAir(it) }
        if (topic !in EsphomeDiscovery.commands || current?.online != true ||
            airAvailabilityEpoch != connectionEpoch.get() || state.value.connection != ConnectionState.CONNECTED) {
            return@synchronized false
        }
        // Never optimistically claim a state change; wait for firmware reports.
        runCatching { transport.publishWithCompletion(topic, payload) { ok ->
            if (!ok) mutable.update { it.copy(lastError = "Air Purifier command could not be written.") }
        } }.getOrDefault(false)
    }

    /** Publish only when the broker and a current, explicit Spooboola availability report agree. */
    fun spooboolaCommand(device: SmartDevice, action: String, value: Int = 0): Boolean = synchronized(stateLock) {
        val current = state.value.devices.firstOrNull { it.key == device.key && it.kind == DeviceKind.SPOOBOOLA }
        if (state.value.connection != ConnectionState.CONNECTED || current?.online != true ||
            !current.explicitAvailability || spooboolaAvailabilityEpochs[current.key] != connectionEpoch.get() ||
            spooboolaOfflineEpochs[current.key] == connectionEpoch.get()) return@synchronized false
        val (topic, payload) = Spooboola.command(current, action, value) ?: return@synchronized false
        // No optimistic state mutation. The fixture's retained state is authoritative.
        runCatching { transport.publishWithCompletion(topic, payload) { ok ->
            if (!ok) mutable.update { it.copy(lastError = "Spooboola command could not be written to the broker.") }
        } }.getOrDefault(false)
    }

    /** Validate the entire RGB/channel update against the current mask before
     * publishing any of it. The firmware accepts individual channel commands. */
    fun spooboolaChannels(device: SmartDevice, duties: Map<Int, Int>): Boolean = synchronized(stateLock) {
        val current = state.value.devices.firstOrNull { it.key == device.key && it.kind == DeviceKind.SPOOBOOLA }
            ?: return@synchronized false
        if (duties.isEmpty() || duties.any { (ch, duty) -> duty !in 0..1000 || !Spooboola.available(current, ch) })
            return@synchronized false
        duties.all { (ch, duty) -> spooboolaCommand(current, "channel/${ch - 1}", duty) }
    }

    fun setProjectorRgbPower(on: Boolean): Boolean =
        enqueueProjectorCommand(ProjectorH801.RGB_COMMAND_TOPIC, ProjectorH801.rgbPowerCommand(on))
    fun setProjectorRgbBrightness(brightness: Int): Boolean {
        val payload = ProjectorH801.rgbBrightnessCommand(brightness)
            ?: return projectorInvalid("Projector RGB brightness must be 0..255.")
        return enqueueProjectorCommand(ProjectorH801.RGB_COMMAND_TOPIC, payload, coalesceKey = "projector:rgb:brightness")
    }
    fun setProjectorRgbColor(red: Int, green: Int, blue: Int): Boolean {
        val payload = ProjectorH801.rgbColorCommand(red, green, blue)
            ?: return projectorInvalid("Projector RGB colour channels must be 0..255.")
        return enqueueProjectorCommand(ProjectorH801.RGB_COMMAND_TOPIC, payload)
    }
    fun setProjectorWhitePower(on: Boolean): Boolean =
        enqueueProjectorCommand(ProjectorH801.WHITE_COMMAND_TOPIC, ProjectorH801.whitePowerCommand(on))
    fun setProjectorWhiteBrightness(brightness: Int): Boolean {
        val payload = ProjectorH801.whiteBrightnessCommand(brightness)
            ?: return projectorInvalid("Projector white brightness must be 0..255.")
        return enqueueProjectorCommand(ProjectorH801.WHITE_COMMAND_TOPIC, payload, coalesceKey = "projector:white:brightness")
    }
    fun setProjectorMotorPower(on: Boolean): Boolean =
        enqueueProjectorCommand(ProjectorH801.MOTOR_COMMAND_TOPIC, ProjectorH801.motorPowerCommand(on))
    fun setProjectorMotorSpeed(speed: Int): Boolean {
        // The firmware maps speed 0 to motor OFF; the speed command itself is
        // only ever a valid 1..100 level.
        if (speed == 0) return setProjectorMotorPower(false)
        val payload = ProjectorH801.motorSpeedCommand(speed)
            ?: return projectorInvalid("Projector motor speed must be 1..100, or 0 for OFF.")
        return enqueueProjectorCommand(ProjectorH801.MOTOR_SPEED_COMMAND_TOPIC, payload, coalesceKey = "projector:motor:speed")
    }
    fun setProjectorMode(mode: ProjectorMode): Boolean =
        enqueueProjectorCommand(ProjectorH801.MODE_COMMAND_TOPIC, ProjectorH801.modeCommand(mode), manualOnly = false)

    /**
     * Serialized all-off: switch to Manual, wait for the firmware to report
     * Manual, then stop the motor and both native lights. No OFF command is sent
     * before the barrier confirms, and every command queued before this call is
     * discarded as stale. LedFx/E1.31 configuration is never modified.
     */
    fun projectorAllOff(): Boolean = enqueueProjectorAllOff()

    private var lastManualRequest: Pair<String, String>? = null
    private var garageChallenge: Pair<String, Long>? = null

    // Called only by the attended confirmation dialog. Never enqueue for reconnection.
    fun supervisedDoor(device: SmartDevice, motion: DoorMotion): Boolean = synchronized(stateLock) {
        val current = state.value.devices.firstOrNull { it.key == device.key } ?: return false
        if (state.value.connection != ConnectionState.CONNECTED ||
            current.kind != DeviceKind.GARAGE_DOOR || current.commandTopic != "garage/door/set" ||
            !current.online || !current.explicitAvailability) return false
        val (challenge, received) = garageChallenge ?: return false
        if (System.nanoTime() - received > 3_000_000_000L) return false
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val request = motion.name to nonce
        if (!transport.publish(current.commandTopic, "${motion.name} $challenge $nonce")) return false
        lastManualRequest = request
        updateDoor(current.key) { it.copy(receipt = "Waiting for controller acknowledgment…") }
        scope.launch {
            delay(16_000)
            synchronized(stateLock) {
                if (lastManualRequest == request) {
                    lastManualRequest = null
                    updateDoor(current.key) { it.copy(receipt = "No controller reply. Check the door before retrying.") }
                }
            }
        }
        true
    }

    fun moveDoor(device: SmartDevice, motion: DoorMotion): Boolean = synchronized(stateLock) {
        val snapshot = state.value
        val current = snapshot.devices.firstOrNull { it.key == device.key } ?: return false
        if (snapshot.connection != ConnectionState.CONNECTED || !current.canMoveDoor(motion) ||
            current.garage != device.garage) return false

        val request = PendingMotion(motion)
        updateDoor(current.key) { it.copy(pending = request, unconfirmed = false) }
        fun expire() = synchronized(stateLock) {
            updateDoor(current.key) {
                if (it.pending === request) it.copy(pending = null, unconfirmed = true) else it
            }
        }
        val accepted = transport.publishWithCompletion(current.commandTopic, motion.name) { written ->
            if (!written) expire()
        }
        if (accepted) scope.launch {
            delay(30_000L)
            expire()
        } else expire()
        accepted
    }

    private fun updateDoor(key: String, change: (GarageState) -> GarageState) {
        mutable.update { state ->
            state.copy(devices = state.devices.map {
                if (it.key == key && it.garage != null) it.copy(garage = change(it.garage)) else it
            })
        }
    }

    fun wake(device: SmartDevice) = if (device.kind == DeviceKind.WAKE) publishValidated("wol/${device.key.substringAfter(':')}/", "wake") else false
    fun setWledColor(device: SmartDevice, color: String): Boolean {
        val normalized = color.trim().uppercase().let { if (it.startsWith('#')) it else "#$it" }
        return if (device.kind == DeviceKind.WLED && normalized.matches(Regex("#[0-9A-F]{6}"))) publishValidated("${wledTopic(device)}/col", normalized) else false
    }
    fun setKasaHsv(device: SmartDevice, hue: Int, saturation: Int, brightness: Int): Boolean =
        kasaHsvPayload(hue, saturation, brightness)?.let { payload ->
            if (device.kind == DeviceKind.KASA) publishValidated(kasaMqttTopic(device.key) + "/feature/hsv/set", payload) else false
        } ?: false
    fun setKasaColorTemperature(device: SmartDevice, kelvin: Int): Boolean =
        kasaColorTemperaturePayload(kelvin)?.let { payload -> if (device.kind == DeviceKind.KASA) publishValidated(kasaMqttTopic(device.key) + "/feature/color_temperature/set", payload) else false } ?: false
    fun setKasaPreset(device: SmartDevice, preset: Int): Boolean =
        kasaPresetPayload(preset)?.let { payload -> if (device.kind == DeviceKind.KASA) publishValidated(kasaMqttTopic(device.key) + "/feature/light_preset/set", payload) else false } ?: false
    fun wledApi(device: SmartDevice, prefix: String, value: Int): Boolean {
        if (device.kind != DeviceKind.WLED || prefix !in setOf("FX", "FP", "SX", "IX", "PL", "TT")) return false
        val range = if (prefix == "PL") 1..250 else if (prefix == "TT") 0..65000 else 0..255
        return value.takeIf { it in range }?.let { publishValidated("${wledTopic(device)}/api", "$prefix=$it") } ?: false
    }
    fun setGeneric(device: SmartDevice, value: String): Boolean {
        val current = state.value.devices.firstOrNull { it.key == device.key && it.kind == DeviceKind.CONTROL } ?: return false
        if (!current.online || state.value.connection != ConnectionState.CONNECTED) return false
        if (current.stateTopic in EsphomeLight.topics || current.stateTopic in ProjectorH801.topics ||
            (EsphomeDiscovery.owns(current.stateTopic) && !GatewayControls.nativeMaintenance(current))) return false
        if (current.directMqtt) {
            val payload = GatewayControls.directPayload(current, value) ?: return false
            return publishValidated(current.commandTopic, payload)
        }
        if (current.controlType == "button" && (!GatewayControls.maintenanceTopic(current.stateTopic) || value != "press")) return false
        if (GatewayControls.nativeMaintenance(current) && state.value.devices.none { EsphomeDiscovery.isAir(it) && it.online && it.explicitAvailability }) return false
        return sendGatewayControl(current, value)
    }
    private fun sendGatewayControl(device: SmartDevice, value: String): Boolean {
        if (device.stateTopic.isBlank() || device.stateTopic in EsphomeLight.topics || device.stateTopic in ProjectorH801.topics ||
            (EsphomeDiscovery.owns(device.stateTopic) && !GatewayControls.nativeMaintenance(device))) return false
        scope.launch(Dispatchers.IO) {
            val sent = GatewayControls.send(device.stateTopic, value)
            mutable.update { it.copy(lastError = if (sent) null else "Gateway rejected ${device.name} control") }
            if (sent) loadGatewayControls()
        }
        return true
    }
    internal fun loadGatewayControls() {
        // Seed previously unknown cards as soon as /api/topics arrives.
        // Do not replace existing enriched cards with incomplete metadata.
        val controls = gatewayFetch { initial -> applyGatewayControls(initial, onlyNew = true) }
        applyGatewayControls(controls)
    }

    private fun applyGatewayControls(snapshot: List<SmartDevice>, onlyNew: Boolean = false) {
        val controls = snapshot.filterNot { it.isNativeGatewayDuplicate() }
        if (controls.isEmpty()) return
        mutable.update { current ->
            val incomingControls = if (onlyNew) {
                val existing = current.devices.mapTo(mutableSetOf()) { it.key }
                controls.filterNot { it.key in existing }
            } else controls
            if (incomingControls.isEmpty()) return@update current
            val keys = incomingControls.mapTo(mutableSetOf()) { it.key }
            val merged = incomingControls.map { incoming ->
                val old = current.devices.firstOrNull { it.key == incoming.key }
                val device = if (incoming.kind == DeviceKind.WLED) merge(old, incoming, retained = false) else incoming
                device.copy(
                    name = prefs.getString("alias:${incoming.key}", null)?.takeIf { it.isNotBlank() } ?: device.name,
                    room = prefs.getString("room:${incoming.key}", null) ?: device.room,
                    favorite = incoming.key in prefs.getStringSet("favorites", emptySet())
                )
            }
            current.copy(devices = (current.devices.filterNot { it.key in keys } + merged).distinctBy { it.key }.sortedDevices())
        }
        controls.filter { it.kind == DeviceKind.WLED }.forEach { loadWledMetadata(it.key.substringAfter(':')) }
    }
    private fun SmartDevice.isNativeGatewayDuplicate(): Boolean =
        !GatewayControls.nativeMaintenance(this) && (key == EsphomeLight.KEY || key == ProjectorH801.KEY ||
            kind == DeviceKind.ESPHOME || kind == DeviceKind.PROJECTOR ||
            stateTopic in EsphomeLight.topics || stateTopic in ProjectorH801.topics ||
            key.removePrefix("control:") in EsphomeLight.topics || key.removePrefix("control:") in ProjectorH801.topics ||
            EsphomeDiscovery.owns(stateTopic) || EsphomeDiscovery.owns(key.removePrefix("control:")))
    private fun wledTopic(device: SmartDevice) = wledMqttTopic(device.key)
    private fun matterCommand(device: SmartDevice, command: Int): Boolean {
        val parts = device.key.removePrefix("matter:").split(':').mapNotNull(String::toIntOrNull); if (parts != listOf(1, 1)) return false
        return publishValidated("matter/rpc/request", JSONObject().put("id", "android-${UUID.randomUUID()}").put("operation", "command").put("node_id", 1).put("endpoint", 1).put("cluster", 6).put("command", command).toString())
    }
    private fun publishValidated(topic: String, payload: String): Boolean {
        if (state.value.connection != ConnectionState.CONNECTED || payload.length > 4096) return false
        return runCatching { transport.publish(topic, payload) }.getOrDefault(false)
    }
    private fun publishGeoCommand(payload: String, update: (SmartDevice) -> SmartDevice): Boolean {
        synchronized(stateLock) {
            if (state.value.connection != ConnectionState.CONNECTED || payload.length > 4096) return false
            val current = state.value.devices.firstOrNull { it.key == EsphomeLight.KEY }
            if (current == null || !current.online) {
                mutable.update { it.copy(lastError = "Control was not sent while the Geo Lamp is offline.") }
                return false
            }
            val revision = geoRevision.get()
            val epoch = connectionEpoch.get()
            val accepted = runCatching {
                transport.publishWithCompletion(EsphomeLight.COMMAND_TOPIC, payload) { completed ->
                    synchronized(stateLock) {
                        if (!completed) {
                            mutable.update { it.copy(lastError = "Geo command could not be written to the broker.") }
                        } else if (connectionEpoch.get() == epoch && geoRevision.get() == revision && state.value.connection == ConnectionState.CONNECTED) {
                            // Guard + commit are atomic with authoritative merges, so a state
                            // message that landed after the socket flush can never be
                            // overwritten by this delayed optimistic update.
                            geoCompletionCheckHook?.invoke()
                            mutable.update { currentState ->
                                currentState.copy(devices = currentState.devices.map {
                                    if (it.key == EsphomeLight.KEY) update(it) else it
                                }, lastError = null)
                            }
                        }
                    }
                }
            }.getOrDefault(false)
            if (!accepted) mutable.update { it.copy(lastError = "Control was not sent. Check the broker connection and try again.") }
            return accepted
        }
    }
    private fun projectorInvalid(message: String): Boolean {
        projectorError(message)
        return false
    }

    private fun projectorError(message: String) {
        mutable.update { it.copy(lastError = message) }
    }

    private fun projectorDevice(): SmartDevice? =
        state.value.devices.firstOrNull { ProjectorH801.isProjectorDevice(it) }

    /** Availability must be freshly observed on this connection, never carried over a reconnect. */
    private fun projectorAvailable(): Boolean {
        if (!projectConnected) {
            projectorError("Projector control was not sent while its control connection is disconnected.")
            return false
        }
        val device = projectorDevice()
        if (device == null || !device.explicitAvailability || !device.online) {
            projectorError("Projector control was not sent until its availability reports online.")
            return false
        }
        if (projectorAvailabilityEpoch != projectorConnectionEpoch.get()) {
            projectorError("Projector control was not sent until its availability is reported on this connection.")
            return false
        }
        return true
    }

    /** Normal RGB/white/motor controls require a freshly reported Manual mode. */
    private fun projectorManualReady(): Boolean {
        if (!projectorAvailable()) return false
        val mode = projectorDevice()?.projector?.mode
        if (projectorModeEpoch != projectorConnectionEpoch.get() || mode == null) {
            projectorError("Projector controls are disabled until its mode is reported on this connection.")
            return false
        }
        if (mode != ProjectorMode.MANUAL) {
            projectorError("Projector controls are only available in Manual mode.")
            return false
        }
        return true
    }

    private fun enqueueProjectorCommand(
        topic: String,
        payload: String,
        coalesceKey: String? = null,
        manualOnly: Boolean = true
    ): Boolean {
        if (if (manualOnly) !projectorManualReady() else !projectorAvailable()) return false
        synchronized(projectorQueueLock) {
            if (projectorAllOffPending) {
                projectorError("Projector control is waiting for the all-off Manual confirmation.")
                return false
            }
            val generation = projectorGeneration.get()
            if (coalesceKey == null) {
                projectorQueue.addLast(ProjectorQueuedCommand.Publish(generation, topic, payload, manualOnly = manualOnly))
            } else {
                // Only the newest slider value for a channel is worth sending.
                projectorQueue.removeAll { it is ProjectorQueuedCommand.Publish && it.coalesceKey == coalesceKey }
                val token = projectorCoalesceToken.incrementAndGet()
                projectorCoalesceTokens[coalesceKey] = token
                projectorQueue.addLast(ProjectorQueuedCommand.Publish(generation, topic, payload, coalesceKey, token, manualOnly))
            }
        }
        projectorWake.trySend(Unit)
        return true
    }

    private fun enqueueProjectorAllOff(): Boolean {
        // All-off and mode switching stay available in Streaming/unknown mode;
        // the all-off barrier itself confirms Manual before touching outputs.
        if (!projectorAvailable()) return false
        synchronized(projectorQueueLock) {
            if (projectorAllOffPending) return false
            // Invalidate and discard every command queued before all-off; the
            // barrier must not race an old slider or light command.
            projectorGeneration.incrementAndGet()
            projectorQueue.clear()
            projectorAllOffPending = true
            projectorQueue.addLast(ProjectorQueuedCommand.AllOff(projectorGeneration.get()))
        }
        mutable.update { it.copy(projectorAllOffPending = true) }
        projectorWake.trySend(Unit)
        return true
    }

    private fun cancelProjectorQueue() {
        synchronized(projectorQueueLock) {
            projectorGeneration.incrementAndGet()
            projectorQueue.clear()
            projectorAllOffPending = false
        }
        mutable.update { it.copy(projectorAllOffPending = false) }
    }

    private suspend fun projectorCommandLoop() {
        for (ignored in projectorWake) {
            while (true) {
                val command = synchronized(projectorQueueLock) { projectorQueue.removeFirstOrNull() } ?: break
                processProjectorCommand(command)
            }
        }
    }

    private suspend fun processProjectorCommand(command: ProjectorQueuedCommand) {
        if (command.generation != projectorGeneration.get()) return
        when (command) {
            is ProjectorQueuedCommand.Publish -> processProjectorPublish(command)
            is ProjectorQueuedCommand.AllOff -> processProjectorAllOff(command)
        }
    }

    private suspend fun processProjectorPublish(command: ProjectorQueuedCommand.Publish) {
        if (command.coalesceKey != null) {
            if (projectorCoalesceWindowMs > 0) delay(projectorCoalesceWindowMs)
            val latest = synchronized(projectorQueueLock) {
                projectorCoalesceTokens[command.coalesceKey] == command.coalesceToken
            }
            if (!latest) return
        }
        if (command.generation != projectorGeneration.get() || projectorAllOffPending) return
        if (if (command.manualOnly) !projectorManualReady() else !projectorAvailable()) return
        if (!publishProjectorAwait(command.topic, command.payload)) {
            projectorError("Projector command could not be written to the broker.")
        }
    }

    private suspend fun processProjectorAllOff(command: ProjectorQueuedCommand.AllOff) {
        try {
            if (command.generation != projectorGeneration.get() || !projectorAvailable()) return
            if (!publishProjectorAwait(ProjectorH801.MODE_COMMAND_TOPIC, ProjectorH801.modeCommand(ProjectorMode.MANUAL))) {
                projectorError("All off could not switch the projector to Manual.")
                return
            }
            if (!awaitManualConfirmation(command.generation)) {
                if (command.generation == projectorGeneration.get()) {
                    projectorError("All off was stopped because Manual mode was not confirmed.")
                }
                return
            }
            if (command.generation != projectorGeneration.get() || !projectorAvailable()) return
            val motor = publishProjectorAwait(ProjectorH801.MOTOR_COMMAND_TOPIC, ProjectorH801.motorPowerCommand(false))
            val rgb = publishProjectorAwait(ProjectorH801.RGB_COMMAND_TOPIC, ProjectorH801.allOffLightCommand())
            val white = publishProjectorAwait(ProjectorH801.WHITE_COMMAND_TOPIC, ProjectorH801.allOffLightCommand())
            if (!(motor && rgb && white)) projectorError("All off could not be fully written to the broker.")
        } finally {
            val cleared = synchronized(projectorQueueLock) {
                if (projectorGeneration.get() == command.generation) {
                    projectorAllOffPending = false
                    true
                } else false
            }
            if (cleared) mutable.update { it.copy(projectorAllOffPending = false) }
        }
    }

    private suspend fun awaitManualConfirmation(generation: Long): Boolean {
        // A cached Manual value from before a reconnect is not a confirmation.
        fun isManual(): Boolean = projectConnected &&
            projectorModeEpoch == projectorConnectionEpoch.get() &&
            state.value.devices.firstOrNull { ProjectorH801.isProjectorDevice(it) }?.projector?.mode == ProjectorMode.MANUAL
        if (isManual()) return true
        withTimeoutOrNull(projectorBarrierTimeoutMs) {
            projectorRevision.first {
                isManual() || !projectConnected || projectorGeneration.get() != generation
            }
        } ?: return false
        return isManual() && projectorGeneration.get() == generation
    }

    private suspend fun publishProjectorAwait(topic: String, payload: String): Boolean {
        if (!projectConnected || payload.length > 4096) return false
        val completion = CompletableDeferred<Boolean>()
        val accepted = runCatching {
            projectorTransport.publishWithCompletion(topic, payload) { completion.complete(it) }
        }.getOrDefault(false)
        if (!accepted) return false
        // QoS 0 has no broker ack; this is the local flush completion boundary.
        return withTimeoutOrNull(projectorPublishTimeoutMs) { completion.await() } ?: false
    }

    private fun connectionChanged(connected: Boolean, error: String?) {
        // A new or lost connection never replays queued native commands.
        cancelProjectorQueue()
        synchronized(stateLock) {
            lastManualRequest = null
            garageChallenge = null
            if (connected) connectionEpoch.incrementAndGet()
            airAvailabilityEpoch = -1L
            spooboolaAvailabilityEpochs.clear()
            spooboolaOfflineEpochs.clear()
            mutable.update { current -> current.copy(devices = current.devices.map {
                if (it.kind == DeviceKind.GARAGE_DOOR) {
                    it.copy(online = false, explicitAvailability = false, garage = GarageState(session = connectionEpoch.get()))
                } else if (EsphomeDiscovery.isAir(it) || it.kind == DeviceKind.SPOOBOOLA) it.copy(online = false, explicitAvailability = false) else it
            }) }
            // With no dedicated projector transport the projector shares this
            // connection, so its session/epochs must follow the wildcard link.
            if (dedicatedProjectorTransport == null) projectConnectionChangedLocked(connected)
            mutable.update { it.copy(connection = if (connected) ConnectionState.CONNECTED else ConnectionState.CONNECTING, lastError = error) }
        }
    }

    private fun projectorConnectionChanged(connected: Boolean, error: String?) {
        // A reconnect/loss of the exact-topic projector link drops queued
        // commands and invalidates availability/mode observed on the old link.
        cancelProjectorQueue()
        synchronized(stateLock) {
            projectConnectionChangedLocked(connected)
            if (!connected && error != null) mutable.update { it.copy(lastError = error) }
        }
    }

    private fun projectConnectionChangedLocked(connected: Boolean) {
        projectConnected = connected
        mutable.update { it.copy(projectorLinkAvailable = connected) }
        if (connected) projectorConnectionEpoch.incrementAndGet()
        projectorRevision.update { it + 1 }
    }

    private fun messageReceived(topic: String, bytes: ByteArray, retained: Boolean) {
        if (topic == "garage/door/result") {
            if (!retained && bytes.size <= 4096) synchronized(stateLock) {
                val (action, nonce) = lastManualRequest ?: return
                val text = runCatching {
                    val obj = JSONObject(bytes.decodeToString())
                    if (obj.getString("nonce") != nonce || obj.getString("action") != action) return
                    when (obj.getString("code")) {
                        "ACK" -> "$action acknowledged. Verify movement by sight."
                        "DECLINED" -> "Controller declined $action."
                        "ERROR" -> "Controller reported an error for $action."
                        else -> null
                    }
                }.getOrNull() ?: return
                lastManualRequest = null
                updateDoor("garage:garage") { it.copy(receipt = text) }
            }
            return
        }
        if (topic == "garage/door/challenge") {
            if (!retained && bytes.size == 32) synchronized(stateLock) {
                val challenge = bytes.decodeToString()
                if (challenge.all { it in '0'..'9' || it in 'a'..'f' }) {
                    garageChallenge = challenge to System.nanoTime()
                }
            }
            return
        }
        // The dedicated projector connection owns H801 state. Ignore the stale
        // wildcard duplicate so a delayed replay can never override it.
        if (dedicatedProjectorTransport != null && topic in ProjectorH801.topics) return
        ingest(topic, bytes, retained)
    }

    private fun projectorMessageReceived(topic: String, bytes: ByteArray, retained: Boolean) {
        if (topic !in ProjectorH801.topics) return
        ingest(topic, bytes, retained)
    }

    private fun ingest(topic: String, bytes: ByteArray, retained: Boolean) {
        val now = clock()
        val result = TopicDiscovery.parse(topic, bytes, now)
        synchronized(stateLock) {
            result.device?.takeIf { it.kind == DeviceKind.SPOOBOOLA && it.explicitAvailability }?.let { incoming ->
                val epoch = connectionEpoch.get()
                spooboolaAvailabilityEpochs[incoming.key] = epoch
                if (!incoming.online) spooboolaOfflineEpochs[incoming.key] = epoch
                else if (!retained || spooboolaOfflineEpochs[incoming.key] != epoch) spooboolaOfflineEpochs.remove(incoming.key)
            }
            result.device?.takeIf { EsphomeDiscovery.isAir(it) && it.explicitAvailability }?.let { incoming ->
                airAvailabilityEpoch = connectionEpoch.get()
                if (!incoming.online) airOfflineEpoch = connectionEpoch.get()
                else if (!retained || airOfflineEpoch != connectionEpoch.get()) airOfflineEpoch = -1L
            }
            result.device?.takeIf { EsphomeLight.isGeoDevice(it) }?.let { incoming ->
                geoRevision.incrementAndGet()
                if (incoming.explicitAvailability) {
                    if (incoming.online) {
                        // A retained online snapshot is authoritative for a new subscription,
                        // but not for an offline observation in the current session.
                        if (!retained || geoOfflineEpoch != connectionEpoch.get()) geoOfflineEpoch = -1L
                    } else {
                        geoOfflineEpoch = connectionEpoch.get()
                    }
                }
            }
            result.device?.takeIf { it.kind == DeviceKind.PROJECTOR }?.let { incoming ->
                if (incoming.explicitAvailability) {
                    projectorAvailabilityEpoch = projectorConnectionEpoch.get()
                    if (incoming.online) {
                        if (!retained || projectorOfflineEpoch != projectorConnectionEpoch.get()) projectorOfflineEpoch = -1L
                    } else {
                        projectorOfflineEpoch = projectorConnectionEpoch.get()
                    }
                }
                if (incoming.projector?.mode != null) projectorModeEpoch = projectorConnectionEpoch.get()
            }
            mutable.update { current ->
                if (!result.recognized) return@update current.copy(ignoredTopics = current.ignoredTopics + 1)
                var devices = current.devices
                result.device?.let { incoming ->
                    val oldIndex = devices.indexOfFirst { it.key == incoming.key }
                    val old = devices.getOrNull(oldIndex)
                    val alias = prefs.getString("alias:${incoming.key}", null)
                    val room = prefs.getString("room:${incoming.key}", "") ?: ""
                    val fav = incoming.key in prefs.getStringSet("favorites", emptySet())
                    val merged = if (incoming.kind == DeviceKind.GARAGE_DOOR) {
                        GarageDoor.merge(old, incoming, retained, connectionEpoch.get())
                    } else merge(old, incoming, retained)
                    val personalized = merged.copy(name = alias?.takeIf(String::isNotBlank) ?: merged.name, room = room, favorite = fav)
                    // Sort only when membership or a sort key changes. Telemetry
                    // updates do not change device order; replace the existing slot.
                    if (old == null) {
                        devices = (devices + personalized).sortedDevices()
                    } else if (old != personalized) {
                        val updated = devices.toMutableList().apply { set(oldIndex, personalized) }
                        devices = if (old.favorite != personalized.favorite) updated.sortedDevices() else updated
                    }
                    if (incoming.kind == DeviceKind.WLED) loadWledMetadata(incoming.key.substringAfter(':'))
                }
                var forecasts = current.forecasts
                result.forecast?.let { f -> val old = forecasts.firstOrNull { it.index == f.index }; val merged = Forecast(f.index, f.date.ifBlank { old?.date.orEmpty() }, f.high.ifBlank { old?.high.orEmpty() }, f.low.ifBlank { old?.low.orEmpty() }, f.sunrise.ifBlank { old?.sunrise.orEmpty() }, f.sunset.ifBlank { old?.sunset.orEmpty() }); forecasts = (forecasts.filterNot { it.index == f.index } + merged).sortedBy { it.index } }
                current.copy(devices = devices, forecasts = forecasts, recognizedTopics = current.recognizedTopics + 1)
            }
            if (result.device?.kind == DeviceKind.PROJECTOR) projectorRevision.update { it + 1 }
        }
    }
    private fun loadWledMetadata(id: String) {
        synchronized(metadataLoading) {
            val now = System.nanoTime() / 1_000_000L
            if (metadataLastFetch[id]?.let { now - it < 60_000L } == true || !metadataLoading.add(id)) return
            metadataLastFetch[id] = now
        }
        scope.launch(Dispatchers.IO) {
            val meta = runCatching { wledFetch(id.lowercase()) }.getOrDefault(WledMetadata())
            mutable.update { state -> state.copy(devices = state.devices.map { d ->
                if (d.key != "wled:${id.uppercase()}") d else d.copy(
                    name = prefs.getString("alias:${d.key}", null)?.takeIf(String::isNotBlank) ?: meta.name.ifBlank { d.name },
                    wledControls = meta.controls.takeIf { it.effects.isNotEmpty() || it.palettes.isNotEmpty() || it.presets.isNotEmpty() } ?: d.wledControls
                )
            }) }
            synchronized(metadataLoading) { metadataLoading.remove(id) }
        }
    }
    private fun merge(old: SmartDevice?, new: SmartDevice, retained: Boolean): SmartDevice = if (old == null) {
        // Retained snapshots are not live observations. Zero means the live
        // timestamp is unknown instead of falsely reporting "Just now".
        if ((new.kind == DeviceKind.ESPHOME || new.kind == DeviceKind.PROJECTOR || new.kind == DeviceKind.SPOOBOOLA) && retained) new.copy(lastSeen = 0L) else new
    } else {
        val inheritedName = if ((new.name.startsWith("WLED ") || new.name.startsWith("Kasa KL125 ")) && !old.name.startsWith("WLED ") && !old.name.startsWith("Kasa KL125 ")) old.name else new.name
        if (EsphomeDiscovery.isAir(new)) {
            val ignoreRetainedOnline = new.explicitAvailability && retained && new.online && airOfflineEpoch == connectionEpoch.get()
            new.copy(
                name = inheritedName,
                readings = (old.readings.associateBy { it.label } + new.readings.associateBy { it.label }).values.toList(),
                power = new.power ?: old.power, level = new.level ?: old.level, color = new.color ?: old.color,
                effect = new.effect ?: old.effect, liveMode = new.liveMode ?: old.liveMode,
                online = if (new.explicitAvailability && !ignoreRetainedOnline) new.online else old.online,
                explicitAvailability = old.explicitAvailability || new.explicitAvailability,
                lastSeen = if (retained) old.lastSeen else new.lastSeen
            )
        } else if (new.kind == DeviceKind.ESPHOME) {
            val ignoreRetainedOnline = new.explicitAvailability && retained && new.online && geoOfflineEpoch == connectionEpoch.get()
            new.copy(
                name = inheritedName,
                readings = (old.readings.associateBy { it.label } + new.readings.associateBy { it.label }).values.toList(),
                power = new.power ?: old.power, level = new.level ?: old.level, effect = new.effect ?: old.effect,
                online = if (new.explicitAvailability && !ignoreRetainedOnline) new.online else old.online,
                explicitAvailability = old.explicitAvailability || new.explicitAvailability,
                lastSeen = if (retained) old.lastSeen else new.lastSeen
            )
        } else if (new.kind == DeviceKind.SPOOBOOLA) {
            val offlineSeen = spooboolaOfflineEpochs[new.key] == connectionEpoch.get()
            new.copy(
                readings = if (new.readings.isEmpty()) old.readings else new.readings,
                power = new.power ?: old.power, level = new.level ?: old.level,
                effect = new.effect ?: old.effect,
                detail = new.detail.ifBlank { old.detail },
                online = if (new.explicitAvailability && (!retained || !new.online || !offlineSeen)) new.online else old.online,
                explicitAvailability = old.explicitAvailability || new.explicitAvailability,
                lastSeen = if (retained) old.lastSeen else new.lastSeen
            )
        } else if (new.kind == DeviceKind.PROJECTOR) {
            val ignoreRetainedOnline = new.explicitAvailability && retained && new.online && projectorOfflineEpoch == projectorConnectionEpoch.get()
            new.copy(
                name = inheritedName,
                readings = (old.readings.associateBy { it.label } + new.readings.associateBy { it.label }).values.toList(),
                projector = mergeProjectorState(old.projector, new.projector),
                online = if (new.explicitAvailability && !ignoreRetainedOnline) new.online else old.online,
                explicitAvailability = old.explicitAvailability || new.explicitAvailability,
                lastSeen = if (retained) old.lastSeen else new.lastSeen
            )
        } else new.copy(
            name = inheritedName,
            readings = (old.readings.associateBy { it.label } + new.readings.associateBy { it.label }).values.toList(),
            // WLED reports power through brightness. Once a toggle sets power explicitly,
            // both switch views prefer it to level, so reconcile it on a live report.
            power = if (new.kind == DeviceKind.WLED && old.power != null && new.level != null && !retained)
                new.level > 0 else new.power ?: old.power,
            level = new.level ?: old.level, color = new.color ?: old.color,
            hue = new.hue ?: old.hue, saturation = new.saturation ?: old.saturation, colorTemperatureKelvin = new.colorTemperatureKelvin ?: old.colorTemperatureKelvin,
            effect = new.effect ?: old.effect,
            online = if ((new.kind == DeviceKind.WLED && new.detail.isNotBlank()) || (new.kind == DeviceKind.KASA && new.power == null && new.level == null && new.hue == null && new.saturation == null && new.colorTemperatureKelvin == null)) old.online else new.online,
            wledControls = old.wledControls
        )
    }
    private fun mergeProjectorState(old: ProjectorState?, incoming: ProjectorState?): ProjectorState {
        val base = old ?: ProjectorState()
        val new = incoming ?: ProjectorState()
        return ProjectorState(
            rgb = ProjectorLight(
                power = new.rgb.power ?: base.rgb.power,
                brightness = new.rgb.brightness ?: base.rgb.brightness,
                color = new.rgb.color ?: base.rgb.color
            ),
            white = ProjectorLight(
                power = new.white.power ?: base.white.power,
                brightness = new.white.brightness ?: base.white.brightness,
                color = new.white.color ?: base.white.color
            ),
            motorPower = new.motorPower ?: base.motorPower,
            motorSpeed = new.motorSpeed ?: base.motorSpeed,
            mode = new.mode ?: base.mode
        )
    }
    private fun List<SmartDevice>.sortedDevices() = DeviceOrdering.sort(this, customDeviceOrder)
    companion object { const val DEFAULT_BROKER = "tcp://192.168.88.14:1883" }
}

private sealed interface ProjectorQueuedCommand {
    val generation: Long
    data class Publish(
        override val generation: Long,
        val topic: String,
        val payload: String,
        val coalesceKey: String? = null,
        val coalesceToken: Long = 0L,
        val manualOnly: Boolean = true
    ) : ProjectorQueuedCommand
    data class AllOff(override val generation: Long) : ProjectorQueuedCommand
}

internal fun wledMqttTopic(deviceKey: String) = "wled/${deviceKey.substringAfter(':').lowercase()}"
internal fun kasaMqttTopic(deviceKey: String) = "kasa/${deviceKey.removePrefix("kasa:").lowercase()}"
internal fun kasaBrightnessPayload(brightness: Int): String? = brightness.takeIf { it in 0..100 }?.toString()
internal fun kasaHsvPayload(hue: Int, saturation: Int, brightness: Int): String? =
    if (hue in 0..360 && saturation in 0..100 && brightness in 0..100) org.json.JSONArray().put(hue).put(saturation).put(brightness).toString() else null
internal fun kasaColorTemperaturePayload(kelvin: Int): String? = kelvin.takeIf { it in 2500..6500 }?.toString()
internal fun kasaPresetPayload(preset: Int): String? = if (preset in 1..4) "Light preset $preset" else null
