package com.bloodsucker.home

import android.os.Bundle
import android.widget.Toast
import kotlinx.coroutines.Job
import com.bloodsucker.home.ui.PendingValue
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.bloodsucker.home.data.DashboardModel
import com.bloodsucker.home.data.DashboardGroup
import com.bloodsucker.home.data.DashboardGroupCache
import com.bloodsucker.home.data.DashboardFilter
import com.bloodsucker.home.data.QuickChoice
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import android.os.SystemClock
import com.bloodsucker.home.ui.AvailabilityPresentation
import com.bloodsucker.home.ui.AvailabilityTracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.bloodsucker.home.data.EsphomeLight
import com.bloodsucker.home.data.EsphomeDiscovery
import com.bloodsucker.home.data.HomeRepository
import com.bloodsucker.home.data.GarageAuth
import com.bloodsucker.home.data.ProjectorH801
import com.bloodsucker.home.data.Spooboola
import com.bloodsucker.home.data.SpooboolaFixture
import com.bloodsucker.home.model.*
import com.bloodsucker.home.ui.KasaColorWheelGeometry
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        (application as BloodsuckerApp).repository.ensureConnected()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Bloodsucker)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The system launch theme already provides the splash screen. Do not
        // keep the dashboard hidden while the broker connects or replays topics.
        setContent {
            BloodsuckerTheme { App() }
        }
    }
}

internal data class DashboardSnapshot(
    val state: AppState,
    val groups: List<DashboardGroup>,
    val availability: AvailabilityPresentation
)

class MainViewModel(private val repository: HomeRepository) : androidx.lifecycle.ViewModel() {
    private val tracker = AvailabilityTracker()
    private val groupCache = DashboardGroupCache()
    private fun snapshot(): DashboardSnapshot {
        val state = repository.state.value
        return DashboardSnapshot(state, groupCache.groups(state.devices, state.dashboard),
            tracker.sample(state, SystemClock.elapsedRealtime()))
    }
    private val presentation = MutableStateFlow(snapshot())
    internal val dashboardSnapshot = presentation.asStateFlow()
    init {
        // The repository still processes every packet and validates commands against
        // authoritative state. Only presentation is sampled; never debounce ingestion
        // or wait for a quiet period (a busy node may never provide one).
        viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(100L)
                presentation.value = snapshot()
            }
        }
    }
    private val notices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    internal val messages = notices.asSharedFlow()
    private var lastAcceptedNotice: Long? = null
    private val bufferedPower = mutableMapOf<String, Job>()
    private fun acceptedNotice(message: String = "Command submitted") {
        val now = SystemClock.elapsedRealtime()
        if (lastAcceptedNotice?.let { now - it < 750L } != true) {
            lastAcceptedNotice = now
            notices.tryEmit(message)
        }
    }
    internal fun unconfirmed() { notices.tryEmit("Device state not confirmed") }
    private fun report(sent: Boolean): Boolean {
        if (sent) acceptedNotice() else notices.tryEmit("Command not sent. Check device availability.")
        return sent
    }
    fun dashboard(change: (DashboardPreferences) -> DashboardPreferences) = repository.updateDashboard(change)
    fun moveDevice(key: String, direction: Int) = repository.moveDevice(key, direction)
    fun resetDeviceOrder() = repository.resetDeviceOrder()
    fun setPower(d: SmartDevice, on: Boolean): Boolean {
        bufferedPower.remove(d.key)?.cancel()
        val raw = repository.state.value
        // Only absolute, idempotent light power commands may survive a brief
        // broker interruption. Never queue gateway, projector, wake or maintenance.
        if (raw.connection != ConnectionState.CONNECTED &&
            presentation.value.availability.brokerOnline &&
            presentation.value.availability.devices[d.key] == true &&
            d.kind in setOf(DeviceKind.WLED, DeviceKind.KASA)) {
            val broker = raw.brokerUri
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            bufferedPower[d.key] = viewModelScope.launch {
                while (SystemClock.elapsedRealtime() < deadline) {
                    delay(100)
                    val current = repository.state.value
                    if (current.brokerUri != broker) return@launch
                    if (SystemClock.elapsedRealtime() >= deadline) break
                    if (current.connection == ConnectionState.CONNECTED) {
                        val device = current.devices.firstOrNull { it.key == d.key && it.kind == d.kind && it.online }
                        if (device != null) {
                            report(repository.setPower(device, on))
                            return@launch
                        }
                    }
                }
                notices.tryEmit("Command expired before reconnect")
            }
            acceptedNotice("Command queued for reconnect")
            return true
        }
        return report(repository.setPower(d, on))
    }
    fun setLevel(d: SmartDevice, value: Int) = report(repository.setLevel(d, value))
    fun geoPercent(d: SmartDevice, percent: Int) = report(repository.setEsphomePercent(d, percent))
    fun geoEffect(d: SmartDevice, effect: String) = report(repository.setEsphomeEffect(d, effect))
    fun airColor(d: SmartDevice, r: Int, g: Int, b: Int) = report(repository.setAirColor(d, r, g, b))
    fun airLive(d: SmartDevice, on: Boolean) = report(repository.setAirLive(d, on))
    private val spooColors = mutableMapOf<String, RgbColor>()
    internal fun rememberSpooColor(key: String, color: RgbColor) {
        if (maxOf(color.red, color.green, color.blue) > 0) spooColors[key] = color
    }
    internal fun spooColor(key: String): RgbColor = spooColors[key] ?: RgbColor(255, 255, 255)
    fun spooChannels(d: SmartDevice, duties: Map<Int, Int>) = report(repository.spooboolaChannels(d, duties))
    fun projectorRgbPower(on: Boolean) = report(repository.setProjectorRgbPower(on))
    fun projectorRgbBrightness(brightness: Int) = report(repository.setProjectorRgbBrightness(brightness))
    fun projectorRgbColor(red: Int, green: Int, blue: Int) = report(repository.setProjectorRgbColor(red, green, blue))
    fun projectorWhitePower(on: Boolean) = report(repository.setProjectorWhitePower(on))
    fun projectorWhiteBrightness(brightness: Int) = report(repository.setProjectorWhiteBrightness(brightness))
    fun projectorMotorPower(on: Boolean) = report(repository.setProjectorMotorPower(on))
    fun projectorMotorSpeed(speed: Int) = report(repository.setProjectorMotorSpeed(speed))
    fun projectorMode(mode: ProjectorMode) = report(repository.setProjectorMode(mode))
    fun projectorAllOff() = report(repository.projectorAllOff())
    fun moveDoor(d: SmartDevice, motion: DoorMotion) {
        if (d.commandTopic != "garage/door/set") {
            report(repository.moveDoor(d, motion))
        } else if (repository.supervisedDoor(d, motion)) {
            notices.tryEmit("Request submitted. Watch the door. Movement is unconfirmed.")
        } else notices.tryEmit("Request not sent. Check the garage key and bridge connection.")
    }
    fun wake(d: SmartDevice) = report(repository.wake(d))
    fun wledApi(d: SmartDevice, prefix: String, value: Int) = report(repository.wledApi(d, prefix, value))
    fun wledColor(d: SmartDevice, color: String) = report(repository.setWledColor(d, color))
    fun kasaHsv(d: SmartDevice, hue: Int, saturation: Int, brightness: Int) = report(repository.setKasaHsv(d, hue, saturation, brightness))
    fun kasaTemperature(d: SmartDevice, kelvin: Int) = report(repository.setKasaColorTemperature(d, kelvin))
    fun kasaPreset(d: SmartDevice, preset: Int) = report(repository.setKasaPreset(d, preset))
    fun generic(d: SmartDevice, value: String) = report(repository.setGeneric(d, value))
    fun favorite(d: SmartDevice) = repository.toggleFavorite(d.key)
    fun alias(d: SmartDevice, name: String, room: String) = repository.setAlias(d.key, name, room)
    fun broker(uri: String) {
        bufferedPower.values.forEach { it.cancel() }
        bufferedPower.clear()
        repository.setBroker(uri)
    }
}

@Composable private fun model(): MainViewModel {
    val app = LocalContext.current.applicationContext as BloodsuckerApp
    return viewModel(factory = object : androidx.lifecycle.ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>) = MainViewModel(app.repository) as T
    })
}

private val LocalAvailability = compositionLocalOf { AvailabilityPresentation() }
private val LocalUnconfirmed = compositionLocalOf<() -> Unit> { {} }
@Composable private fun shownOnline(device: SmartDevice): Boolean =
    if (device.garage != null) device.online else LocalAvailability.current.devices[device.key] ?: device.online

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun App(vm: MainViewModel = model()) {
    val snapshot by vm.dashboardSnapshot.collectAsStateWithLifecycle()
    val state = snapshot.state
    val availability = snapshot.availability
    val groups = snapshot.groups
    var filter by rememberSaveable { mutableStateOf(DashboardFilter.ALL) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var settings by rememberSaveable { mutableStateOf(false) }
    var arranging by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    val context = LocalContext.current
    var activeToast by remember { mutableStateOf<Toast?>(null) }
    fun showNotice(message: String) {
        activeToast?.cancel()
        activeToast = Toast.makeText(context, message, Toast.LENGTH_SHORT).also { it.show() }
    }
    DisposableEffect(Unit) { onDispose { activeToast?.cancel() } }
    val connected = state.connection == ConnectionState.CONNECTED
    val displayConnected = connected
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { vm.messages.collect { showNotice(it) } }
    LaunchedEffect(state.lastError) {
        val error = state.lastError ?: return@LaunchedEffect
        if (error.contains("command", true) || error.contains("control", true) ||
            error.contains("manual", true) || error.contains("rejected", true)) {
            showNotice(error)
        }
    }
    BackHandler(enabled = selected == null && (arranging || settings || searching)) {
        when {
            arranging -> arranging = false
            settings -> settings = false
            else -> { searching = false; query = "" }
        }
    }
    val candidates = remember(groups, filter, searching, query, state.dashboard.showWeather) {
        if (searching) groups.filter { DashboardModel.search(it, query) }
        else groups.filter { DashboardModel.matches(it, filter) && (it.primary.kind != DeviceKind.WEATHER || state.dashboard.showWeather) }
    }
    CompositionLocalProvider(LocalAvailability provides availability, LocalUnconfirmed provides vm::unconfirmed) {
        Scaffold(
            topBar = {
                if (searching && !settings && !arranging) {
                    val focus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focus.requestFocus() }
                    TopAppBar(
                        navigationIcon = { IconButton({ searching = false; query = "" }) { Icon(Icons.Default.ArrowBack, "Close search") } },
                        title = {
                            TextField(query, { query = it }, modifier = Modifier.fillMaxWidth().focusRequester(focus),
                                placeholder = { Text("Search all devices") }, singleLine = true,
                                trailingIcon = { if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Default.Close, "Clear search") } })
                        }
                    )
                } else {
                    TopAppBar(
                        navigationIcon = { if (settings || arranging) IconButton({ settings = false; arranging = false }) { Icon(Icons.Default.ArrowBack, "Back") } },
                        title = {
                            if (settings || arranging) Text(if (settings) "Settings" else "Arrange devices", style = MaterialTheme.typography.titleLarge)
                            else Text(buildAnnotatedString {
                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)) { append("Blood") }
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("sucker") }
                            }, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        actions = {
                            if (arranging) TextButton({ arranging = false }) { Text("Done") }
                            else if (!settings) {
                                Icon(
                                    if (connected) Icons.Default.Wifi else Icons.Default.Sync,
                                    if (connected) "Broker connected" else "Reconnecting to broker",
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                    tint = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary
                                )
                                IconButton({ searching = true }) { Icon(Icons.Default.Search, "Search all devices") }
                                IconButton({ arranging = true }) { Icon(Icons.Default.Reorder, "Arrange devices") }
                                IconButton({ settings = true }) { Icon(Icons.Default.Settings, "Settings") }
                            }
                        }
                    )
                }
            }
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                when {
                    settings -> CompactSettings(state, vm)
                    arranging -> ArrangeDevices(groups, state.dashboard, vm)
                    else -> Column(Modifier.fillMaxSize()) {
                        if (!searching) {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                DashboardFilter.entries.forEach { choice ->
                                    if (choice != DashboardFilter.HIDDEN || groups.any { it.hidden }) {
                                        FilterChip(selected = filter == choice, onClick = {
                                            filter = choice
                                            scope.launch { listState.scrollToItem(0) }
                                        }, label = { Text(choice.title) })
                                    }
                                }
                            }
                        }
                        if (searching) Text("${candidates.size} of ${groups.size} devices", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
                        LazyColumn(Modifier.fillMaxSize().imePadding(), state = listState, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                            if (candidates.isEmpty()) item {
                                val message = when {
                                    searching -> "No matching devices"
                                    groups.isEmpty() && !connected -> "Connecting to broker…"
                                    groups.isEmpty() -> "Listening for devices…"
                                    else -> "No devices in this view"
                                }
                                Text(message, Modifier.padding(16.dp))
                            }
                            items(candidates, key = { it.key }) { group ->
                                CompactDeviceRow(group, state.dashboard.quick[group.key], displayConnected, vm,
                                    open = { selected = group.key }, edit = { editing = group.key })
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        }
        val group = groups.firstOrNull { it.key == selected }
        if (group != null) {
            ModalBottomSheet(onDismissRequest = { selected = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)) {
                key(group.key) { DeviceDetails(group, state, vm, edit = { editing = group.key }) }
            }
        }
        groups.firstOrNull { it.key == editing }?.let { g ->
            EditGroupDialog(g, state.dashboard, vm) { editing = null }
        }
    }
}

@Composable private fun CompactDeviceRow(group: DashboardGroup, quickId: String?, connected: Boolean,
                                         vm: MainViewModel, open: () -> Unit, edit: () -> Unit) {
    val p = group.primary
    val online = shownOnline(p)
    val power = group.reportedPower()
    val powerDevice = group.powerDevice
    val summary = buildList {
        if (!online) add("Offline")
        p.garage?.let {
            add(it.position.label)
            if (online) add("Online")
            if (it.fault != null) add("Fault")
        }
        if (group.hidden) add("Hidden")
        if (group.room.isNotBlank()) add(group.room)
        group.readings.filter { DashboardModel.environmental(it.label) }.take(2).forEach { add(it.value) }
        val fixture = group.fixture
        if (fixture != null) {
            fixture.brightness(p)?.let { add("Brightness $it%") }
            fixture.whiteChannel?.let { ch -> Spooboola.duty(p, ch)?.let { add("White ${(it + 5) / 10}%") } }
            fixture.motorChannel?.let { ch -> Spooboola.duty(p, ch)?.let { add("Motor ${(it + 5) / 10}%") } }
        } else if (p.kind == DeviceKind.PROJECTOR) p.projector?.mode?.let { add(it.wireValue) }
        else if (p.liveMode == true) add("LedFx")
        else p.effect?.takeIf { it != "None" }?.let { add(it) }
        if (group.fixture == null && group.lights && p.level != null) add("${percent(p)}%")
        if (isEmpty()) add(if (group.fixture != null) "Party light" else if (group.controls.isNotEmpty()) "${group.controls.size} controls" else p.kind.name.lowercase().replaceFirstChar(Char::uppercase))
    }.joinToString(" · ")
    val quick = remember(group, quickId) {
        quickId?.let { id -> DashboardModel.quickChoices(group).firstOrNull { it.id == id } }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).combinedDeviceClick(open, edit).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            val fixtureColor = group.fixture?.color(p)
            val tint = fixtureColor?.takeIf { maxOf(it.red, it.green, it.blue) > 0 }
                ?.let { Color(it.red, it.green, it.blue) } ?: kindColor(p.kind)
            Icon(if (group.lights) Icons.Outlined.Lightbulb else kindIcon(p.kind), null, Modifier.size(24.dp), tint = tint)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(group.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                    if (group.pinned) Icon(Icons.Default.Star, "Pinned", Modifier.padding(start = 3.dp).size(14.dp))
                }
                Text(summary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (online) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            }
        }
        if (quick != null) TextButton({ runQuick(group, quick, vm) }, enabled = connected && online, contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text(quick.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 88.dp))
        } else if (p.kind == DeviceKind.WAKE) {
            TextButton({ vm.wake(p) }, enabled = connected) { Text("Wake") }
        }
        if (power != null && powerDevice != null) key(powerDevice.key) {
            OptimisticSwitch(power, connected && shownOnline(powerDevice)) { vm.setPower(powerDevice, it) }
        }
        else IconButton(open) { Icon(Icons.Default.ChevronRight, "Device controls") }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedDeviceClick(open: () -> Unit, edit: () -> Unit): Modifier =
    combinedClickable(onClick = open, onLongClick = edit, onLongClickLabel = "Device options")

private fun percent(d: SmartDevice): Int = if (d.kind == DeviceKind.KASA || d.kind == DeviceKind.MATTER) d.level?.coerceIn(0, 100) ?: 0
    else EsphomeLight.brightnessToPercent(d.level ?: 0)

private fun runQuick(group: DashboardGroup, choice: QuickChoice, vm: MainViewModel) {
    val p = group.primary
    when {
        choice.id == "live" -> vm.airLive(p, true)
        choice.id == "all-off" -> vm.projectorAllOff()
        choice.id == "streaming" -> vm.projectorMode(ProjectorMode.STREAMING)
        choice.id == "wake" -> vm.wake(p)
        choice.id.startsWith("preset:") -> choice.id.substringAfter(':').toIntOrNull()?.let { vm.wledApi(p, "PL", it) }
        choice.id.startsWith("effect:") -> vm.geoEffect(p, choice.id.substringAfter(':'))
        choice.id.startsWith("generic-effect:") -> group.controls.firstOrNull { d -> choice.id.startsWith("generic-effect:${d.key}:") }?.let { d -> vm.generic(d, "effect:" + choice.id.removePrefix("generic-effect:${d.key}:")) }
        choice.id.startsWith("kasa:") -> choice.id.substringAfter(':').toIntOrNull()?.let { vm.kasaPreset(p, it) }
    }
}

@Composable private fun DeviceDetails(group: DashboardGroup, state: AppState, vm: MainViewModel, edit: () -> Unit) {
    val p = group.primary
    val connected = state.connection == ConnectionState.CONNECTED
    val displayConnected = connected || LocalAvailability.current.brokerOnline
    val enabled = displayConnected && shownOnline(p)
    val ordinary = remember(group) { group.controls.filterNot { it.controlType == "button" } }
    val maintenance = remember(group) { group.controls.filter { it.controlType == "button" } }
    val measurements = remember(group) { group.readings.filterNot { DashboardModel.diagnostic(it.label) ||
        (group.lights && it.label in setOf("Effect", "Palette", "Preset", "Speed", "Intensity", "Brightness", "Color")) } }
    val diagnostic = remember(group) { group.readings.filter { DashboardModel.diagnostic(it.label) } }
    var diagnosticsOpen by rememberSaveable { mutableStateOf(false) }
    var forecastOpen by rememberSaveable { mutableStateOf(false) }
    var maintenanceOpen by rememberSaveable { mutableStateOf(false) }
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.85f).dp
    // A busy ESPHome node can expose dozens of text fields, sliders and readings.
    // Compose only visible rows and preserve identity when new state arrives.
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight).navigationBarsPadding().imePadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item(key = "header", contentType = "header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(group.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    if (!shownOnline(p)) Text("Offline", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    else if (group.room.isNotBlank()) Text(group.room, style = MaterialTheme.typography.bodySmall)
                }
                IconButton(edit) { Icon(Icons.Default.MoreVert, "Device options") }
            }
        }
        if (p.kind !in setOf(DeviceKind.CONTROL, DeviceKind.SENSOR, DeviceKind.GOVEE, DeviceKind.WEATHER)) {
            item(key = "native", contentType = "native") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (p.kind) {
                        DeviceKind.GARAGE_DOOR -> GarageDoorCard(p, group.name, connected, vm)
                        DeviceKind.WLED -> CompactWled(p, vm, enabled)
                        DeviceKind.KASA -> CompactKasa(p, vm, enabled)
                        DeviceKind.ESPHOME -> CompactEsphome(p, vm, enabled)
                        DeviceKind.PROJECTOR -> CompactProjector(p, state, vm)
                        DeviceKind.SPOOBOOLA -> group.fixture?.let { CompactSpooboola(p, it, vm, connected && p.online && p.explicitAvailability) }
                        DeviceKind.MATTER -> {
                            PowerRow("Power", p.power, enabled) { vm.setPower(p, it) }
                            p.level?.let { CompactSlider("Fan speed", it, 0..100, enabled, "%") { v -> vm.setLevel(p, v) } }
                        }
                        DeviceKind.SWITCH -> PowerRow("Power", p.power, enabled) { vm.setPower(p, it) }
                        DeviceKind.WAKE -> Button({ vm.wake(p) }, enabled = connected) { Text("Wake") }
                        else -> Unit
                    }
                }
            }
        }
        items(ordinary, key = { "control:" + it.key }, contentType = { it.controlType }) { d ->
            Column { GenericControlPanel(d, vm, displayConnected && shownOnline(d)) }
        }
        if (measurements.isNotEmpty()) {
            item(key = "readings-header") {
                Column {
                    HorizontalDivider()
                    Text("Readings", style = MaterialTheme.typography.titleSmall)
                }
            }
            items(measurements, key = { "reading:" + it.label }, contentType = { "reading" }) { r -> DiagnosticRow(r.label, r.value) }
        }
        if (diagnostic.isNotEmpty()) {
            item(key = "diagnostics-header") { DetailSectionHeader("Diagnostics", diagnosticsOpen) { diagnosticsOpen = !diagnosticsOpen } }
            if (diagnosticsOpen) items(diagnostic, key = { "diagnostic:" + it.label }, contentType = { "reading" }) { r -> DiagnosticRow(r.label, r.value) }
        }
        if (p.kind == DeviceKind.WEATHER && state.forecasts.isNotEmpty()) {
            item(key = "forecast-header") { DetailSectionHeader("Forecast", forecastOpen) { forecastOpen = !forecastOpen } }
            if (forecastOpen) items(state.forecasts, key = { "forecast:" + it.index }, contentType = { "reading" }) { f ->
                DiagnosticRow(f.date.ifBlank { "Day ${f.index + 1}" }, "${f.high}° / ${f.low}°")
            }
        }
        if (maintenance.isNotEmpty()) {
            item(key = "maintenance-header") { DetailSectionHeader("Maintenance", maintenanceOpen) { maintenanceOpen = !maintenanceOpen } }
            if (maintenanceOpen) items(maintenance, key = { "maintenance:" + it.key }, contentType = { "button" }) { d ->
                GenericControlPanel(d, vm, connected && d.online)
            }
        }
        if (!p.supported) item(key = "unsupported") { Text("Measurements are not decoded for this device.", style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable private fun DetailSectionHeader(title: String, open: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = toggle), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, if (open) "Collapse" else "Expand")
    }
}

@Composable private fun EditGroupDialog(group: DashboardGroup, prefs: DashboardPreferences, vm: MainViewModel, close: () -> Unit) {
    var name by remember(group.key) { mutableStateOf(group.name) }
    var room by remember(group.key) { mutableStateOf(group.room) }
    var pin by remember(group.key) { mutableStateOf(group.pinned) }
    var hidden by remember(group.key) { mutableStateOf(group.hidden) }
    var quick by remember(group.key) { mutableStateOf(prefs.quick[group.key].orEmpty()) }
    val choices = DashboardModel.quickChoices(group)
    AlertDialog(onDismissRequest = close, title = { Text("Device options") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
            OutlinedTextField(room, { room = it }, label = { Text("Room") }, singleLine = true)
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Pin device", Modifier.weight(1f)); Switch(pin, { pin = it }) }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Hide from normal views", Modifier.weight(1f)); Switch(hidden, { hidden = it }) }
            if (choices.isNotEmpty()) ChoiceRow("Quick action", choices.firstOrNull { it.id == quick }?.label ?: "None",
                listOf("" to "None") + choices.map { it.id to it.label }, true) { quick = it }
        }
    }, confirmButton = {
        TextButton({
            vm.dashboard { old -> old.copy(
                names = if (name.isBlank()) old.names - group.key else old.names + (group.key to name.trim()),
                rooms = old.rooms + (group.key to room.trim()), pinned = old.pinned + (group.key to pin),
                hidden = if (hidden) old.hidden + group.key else old.hidden - group.key,
                quick = if (quick.isBlank()) old.quick - group.key else old.quick + (group.key to quick)
            ) }
            close()
        }) { Text("Save") }
    }, dismissButton = { TextButton(close) { Text("Cancel") } })
}

@Composable private fun ArrangeDevices(groups: List<DashboardGroup>, prefs: DashboardPreferences, vm: MainViewModel) {
    val keys = groups.map { it.key }
    val order = remember { mutableStateListOf<String>().apply { addAll(keys) } }
    val currentGroups by rememberUpdatedState(groups.associateBy { it.key })
    val list = rememberLazyListState()
    var dragged by remember { mutableStateOf<String?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val currentKeys by rememberUpdatedState(keys)
    val edgePx = with(LocalDensity.current) { 56.dp.toPx() }
    val scrollPx = with(LocalDensity.current) { 12.dp.toPx() }
    fun persist() {
        val snapshot = order.toList()
        vm.dashboard { it.copy(order = DashboardModel.reorder(it.order, snapshot)) }
    }
    fun move(key: String, target: Int, save: Boolean = true): Boolean {
        val from = order.indexOf(key)
        if (from < 0 || target !in order.indices || from == target) return false
        order.removeAt(from); order.add(target, key)
        if (save) persist()
        return true
    }
    fun moveToPointer() {
        val key = dragged ?: return
        val target = list.layoutInfo.visibleItemsInfo.minByOrNull { kotlin.math.abs(dragY - (it.offset + it.size / 2f)) }?.index ?: return
        move(key, target, false)
    }
    LaunchedEffect(keys.toSet(), dragged) {
        if (dragged == null) {
            order.retainAll(keys.toSet()); order.addAll(keys.filterNot { it in order })
        }
    }
    LaunchedEffect(dragged) {
        while (dragged != null && isActive) {
            val layout = list.layoutInfo
            val delta = when {
                dragY < layout.viewportStartOffset + edgePx -> -scrollPx
                dragY > layout.viewportEndOffset - edgePx -> scrollPx
                else -> 0f
            }
            if (delta != 0f) { list.scrollBy(delta); moveToPointer() }
            delay(16)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Hold a handle and drag. Hidden devices are included.", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton({
                vm.resetDeviceOrder()
                vm.dashboard { it.copy(order = emptyList()) }
                order.clear(); order.addAll(currentKeys.sorted())
                persist()
            }) { Text("Reset") }
        }
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(order, key = { it }) { key ->
                val g = currentGroups[key]
                if (g != null) {
                    val idx = order.indexOf(key)
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).background(
                        if (dragged == key) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
                    ).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(48.dp).semantics {
                            customActions = listOf(
                                CustomAccessibilityAction("Move up") { move(key, order.indexOf(key) - 1) },
                                CustomAccessibilityAction("Move down") { move(key, order.indexOf(key) + 1) },
                                CustomAccessibilityAction("Move to top") { move(key, 0) }
                            )
                        }.pointerInput(key) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { point ->
                                    val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
                                    if (item != null) { dragged = key; dragY = item.offset + point.y }
                                },
                                onDragEnd = { if (dragged == key) { dragged = null; persist() } },
                                onDragCancel = { if (dragged == key) { dragged = null; persist() } }
                            ) { change, delta ->
                                if (dragged == key) { change.consume(); dragY += delta.y; moveToPointer() }
                            }
                        }, contentAlignment = Alignment.Center) { Icon(Icons.Default.DragHandle, "Drag to reorder") }
                        Column(Modifier.weight(1f)) {
                            Text(g.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (g.hidden) Text("Hidden", style = MaterialTheme.typography.labelSmall)
                        }
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "Arrange options") }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem(text = { Text("Move to top") }, onClick = { move(key, 0); menu = false }, enabled = idx > 0)
                                DropdownMenuItem(text = { Text("Move up") }, onClick = { move(key, idx - 1); menu = false }, enabled = idx > 0)
                                DropdownMenuItem(text = { Text("Move down") }, onClick = { move(key, idx + 1); menu = false }, enabled = idx < order.lastIndex)
                                DropdownMenuItem(text = { Text(if (g.pinned) "Unpin" else "Pin") }, onClick = {
                                    vm.dashboard { it.copy(pinned = it.pinned + (key to !g.pinned)) }; menu = false
                                })
                                DropdownMenuItem(text = { Text(if (g.hidden) "Show" else "Hide") }, onClick = {
                                    vm.dashboard { it.copy(hidden = if (g.hidden) it.hidden - key else it.hidden + key) }; menu = false
                                })
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

/** Keep requested values separate from repository state; the latest request owns
 * a fixed confirmation window, even if older MQTT reports arrive meanwhile. */
@Composable private fun OptimisticSwitch(reported: Boolean, enabled: Boolean, send: (Boolean) -> Boolean) {
    var pending by remember { mutableStateOf<PendingValue<Boolean>?>(null) }
    val latestReported by rememberUpdatedState(reported)
    val unconfirmed = LocalUnconfirmed.current
    LaunchedEffect(pending) {
        val request = pending ?: return@LaunchedEffect
        delay((request.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        if (request.unconfirmed(latestReported)) unconfirmed()
        pending = null
    }
    Switch(pending?.value ?: reported, { value ->
        pending = if (send(value)) PendingValue(value, SystemClock.elapsedRealtime() + 8_000L) else null
    }, enabled = enabled)
}

@Composable private fun PowerRow(label: String, power: Boolean?, enabled: Boolean, send: (Boolean) -> Boolean) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        if (power != null) OptimisticSwitch(power, enabled, send)
        else {
            TextButton({ send(true) }, enabled = enabled) { Text("On") }
            TextButton({ send(false) }, enabled = enabled) { Text("Off") }
        }
    }
}

/** Device reports cannot snap the slider back while a gesture is in progress. */
@Composable private fun CompactSlider(label: String, reported: Int?, range: IntRange, enabled: Boolean,
                                     suffix: String = "", stacked: Boolean = false, send: (Int) -> Boolean) {
    var local by remember { mutableFloatStateOf((reported ?: range.first).coerceIn(range).toFloat()) }
    var dragging by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingValue<Int>?>(null) }
    val latestReported by rememberUpdatedState(reported)
    val unconfirmed = LocalUnconfirmed.current
    LaunchedEffect(pending) {
        val request = pending ?: return@LaunchedEffect
        delay((request.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        if (request.unconfirmed(latestReported)) unconfirmed()
        pending = null
    }
    LaunchedEffect(reported, dragging, pending) {
        if (!dragging && pending == null && reported != null) local = reported.coerceIn(range).toFloat()
    }
    val valueText = if (reported == null && !dragging && pending == null) "—" else "${local.roundToInt()}$suffix"
    val slider: @Composable (Modifier) -> Unit = { modifier ->
        Slider(local, { dragging = true; local = it }, modifier = modifier,
            enabled = enabled, valueRange = range.first.toFloat()..range.last.toFloat(),
            onValueChangeFinished = {
                val value = local.roundToInt().coerceIn(range)
                pending = if (send(value)) PendingValue(value, SystemClock.elapsedRealtime() + 8_000L) else null
                if (pending == null) local = (reported ?: range.first).coerceIn(range).toFloat()
                dragging = false
            })
    }
    if (stacked) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                Text(valueText, style = MaterialTheme.typography.labelLarge)
            }
            slider(Modifier.fillMaxWidth())
        }
    } else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.widthIn(min = 80.dp, max = 104.dp), style = MaterialTheme.typography.bodyMedium)
            slider(Modifier.weight(1f).padding(horizontal = 4.dp))
            Text(valueText, Modifier.widthIn(min = 42.dp), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable private fun Collapsible(title: String, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, if (open) "Collapse" else "Expand")
    }
    if (open) Column(verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
}

@Composable private fun ChoiceRow(label: String, selected: String, options: List<Pair<String, String>>, enabled: Boolean, send: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        TextButton({ open = true }, enabled = enabled && options.isNotEmpty(), modifier = Modifier.widthIn(max = 220.dp)) {
            Text(selected, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Default.ArrowDropDown, null)
        }
    }
    if (open) {
        var query by remember { mutableStateOf("") }
        val matches = remember(options, query) { options.filter { it.second.contains(query, ignoreCase = true) } }
        AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
            Column {
                if (options.size > 8) OutlinedTextField(query, { query = it }, label = { Text("Search") }, singleLine = true)
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(matches, key = { it.first }) { option ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = false; send(option.first) },
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(option.second, Modifier.weight(1f))
                            if (option.second == selected) Icon(Icons.Default.Check, "Selected")
                        }
                    }
                }
            }
        }, confirmButton = { TextButton({ open = false }) { Text("Cancel") } })
    }
}

@Composable private fun PresetRow(label: String, values: List<NamedValue>, current: Int?, enabled: Boolean, send: (Int) -> Unit) {
    if (values.isEmpty()) return
    ChoiceRow(label, values.firstOrNull { it.value == current }?.name ?: "Choose", values.map { it.value.toString() to it.name }, enabled) {
        it.toIntOrNull()?.let(send)
    }
}

@Composable private fun ColorRow(color: RgbColor?, enabled: Boolean, brightness: Int? = null, label: String = "Color", showHex: Boolean = true, send: (Int, Int, Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val rgb = color ?: RgbColor(255,255,255)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        TextButton({ open = true }, enabled = enabled) {
            Box(Modifier.size(28.dp).background(Color(rgb.red, rgb.green, rgb.blue), RoundedCornerShape(6.dp)))
            Spacer(Modifier.width(8.dp)); Text(if (showHex) color?.toHex() ?: "Choose" else "Choose color")
        }
    }
    if (open) {
        val initial = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(android.graphics.Color.rgb(rgb.red,rgb.green,rgb.blue), it) } }
        var hue by remember { mutableFloatStateOf(initial[0]) }
        var sat by remember { mutableFloatStateOf(initial[1] * 100) }
        var value by remember { mutableFloatStateOf(brightness?.toFloat() ?: initial[2] * 100) }
        AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
            KasaColorWheel(hue, sat, value) { h, s, v -> hue = h; sat = s; value = v }
        }, confirmButton = {
            TextButton({
                val c = android.graphics.Color.HSVToColor(floatArrayOf(hue,sat / 100f,value / 100f))
                send(android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c)); open = false
            }, enabled = enabled) { Text("Apply") }
        }, dismissButton = { TextButton({ open = false }) { Text("Cancel") } })
    }
}

private fun rgb(raw: String?): RgbColor? = raw?.removePrefix("#")?.takeLast(6)?.toIntOrNull(16)?.let { RgbColor(it shr 16 and 255,it shr 8 and 255,it and 255) }
private fun readingInt(device: SmartDevice, label: String) = device.readings.firstOrNull { it.label == label }?.value?.toIntOrNull()

@Composable private fun GenericControlPanel(d: SmartDevice, vm: MainViewModel, enabled: Boolean) {
    val label = d.name.substringAfterLast(" · ")
    when (d.controlType) {
        "switch", "scroll-power" -> PowerRow(label, d.power, enabled) { vm.generic(d, if (it) "on" else "off") }
        "light", "rtx2070" -> {
            PowerRow(label, d.power, enabled) { vm.generic(d, if (it) "on" else "off") }
            if (d.level != null) CompactSlider("Brightness", EsphomeLight.brightnessToPercent(d.level), 0..100, enabled, "%") { vm.generic(d, EsphomeLight.percentToBrightness(it).toString()) }
            if (d.color != null) ColorRow(rgb(d.color), enabled) { r,g,b -> vm.generic(d, RgbColor(r,g,b).toHex()) }
            if (d.controlOptions.isNotEmpty()) ChoiceRow("Effect", d.effect ?: "Choose", d.controlOptions.map { it to it }, enabled) { vm.generic(d, "effect:$it") }
        }
        "select" -> ChoiceRow(label, d.readings.firstOrNull()?.value ?: "Choose", d.controlOptions.map { it to it }, enabled) { vm.generic(d, it) }
        "button" -> {
            var confirm by remember { mutableStateOf(false) }
            TextButton({ confirm = true }, enabled = enabled) { Text(label) }
            if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(label) },
                text = { Text("Run this maintenance action?") }, confirmButton = { TextButton({ confirm = false; vm.generic(d, "press") }, enabled = enabled) { Text("Run") } },
                dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
        }
        else -> when {
            d.controlType.contains("brightness") || d.controlType.contains("speed") -> {
                val max = if (d.controlType.startsWith("flex-")) 100 else 255
                CompactSlider(label, d.numericValue?.roundToInt()?.let { (it * 100.0 / max).roundToInt() }, 0..100, enabled, "%") {
                    vm.generic(d, (it * max / 100.0).roundToInt().coerceAtLeast(if (d.controlType == "flex-speed") 1 else 0).toString())
                }
            }
            d.controlType == "number" -> {
                var input by rememberSaveable { mutableStateOf(d.numericValue?.toString().orEmpty()) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(input, { input = it }, label = { Text(label) }, singleLine = true, modifier = Modifier.weight(1f), enabled = enabled)
                    TextButton({ vm.generic(d, input) }, enabled = enabled && input.toDoubleOrNull()?.isFinite() == true) { Text("Set") }
                }
            }
            d.controlType.contains("color") -> ColorRow(rgb(d.color), enabled) { r,g,b -> vm.generic(d, RgbColor(r,g,b).toHex()) }
            d.controlType.contains("text") -> {
                var input by rememberSaveable { mutableStateOf(d.readings.firstOrNull()?.value.orEmpty()) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(input, { input = it.take(240) }, label = { Text(label) }, singleLine = true, modifier = Modifier.weight(1f), enabled = enabled)
                    TextButton({ vm.generic(d, input) }, enabled = enabled) { Text("Send") }
                }
            }
            else -> DiagnosticRow(label, d.readings.firstOrNull()?.value ?: "No compatible control")
        }
    }
}

@Composable private fun GarageDoorCard(d: SmartDevice, name: String, connected: Boolean, vm: MainViewModel) {
    val door = d.garage ?: return
    val manual = d.commandTopic == "garage/door/set"
    var configured by remember(d.key) { mutableStateOf(manual && GarageAuth.configured()) }
    var editing by remember(d.key) { mutableStateOf(false) }
    var entry by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var confirm by remember(d.key, door, connected, d.online) { mutableStateOf<DoorMotion?>(null) }
    val tint = when (door.position) {
        DoorPosition.OPEN -> MaterialTheme.colorScheme.primary
        DoorPosition.CLOSED -> Color(0xFF00897B)
        DoorPosition.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Garage, null, tint = tint)
                Text(door.position.label, Modifier.weight(1f), color = tint, style = MaterialTheme.typography.titleMedium)
                Text(if (connected && d.online) "Online" else "Offline")
            }
            door.fault?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (manual) {
                Text(when (door.contact) {
                    0 -> "Sensor reports magnet present"
                    1 -> "Sensor reports magnet absent"
                    else -> "No contact reading"
                })
                door.receipt?.let { Text(it) }
                Text("Supervised operation only. Confirm actual position by sight.")
                TextButton({ editing = !editing; entry = ""; failed = false }) {
                    Text(if (editing) "Cancel" else if (configured) "Replace garage key" else "Add garage key")
                }
                if (editing) {
                    OutlinedTextField(entry, { entry = it.trim().take(32) }, singleLine = true,
                        label = { Text("32 hexadecimal characters") },
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Password))
                    TextButton({
                        failed = !GarageAuth.importKey(entry)
                        entry = ""
                        if (!failed) { configured = true; editing = false }
                    }, enabled = entry.length == 32) { Text("Save in Android Keystore") }
                    if (failed) Text("Unable to store key", color = MaterialTheme.colorScheme.error)
                }
            }
            if (door.pending != null) Text("Waiting for a position update…")
            if (door.unconfirmed) Text("Motion unconfirmed. Check the door before retrying.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DoorMotion.entries.forEach { motion ->
                    Button({ confirm = motion }, Modifier.weight(1f),
                        enabled = connected && confirm == null &&
                            (if (manual) configured && !editing && d.online && d.explicitAvailability
                             else d.canMoveDoor(motion))) { Text(motion.label) }
                }
            }
        }
    }
    confirm?.let { motion ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${motion.label} $name?") },
            text = { Text(if (manual)
                "I can see the stationary door, have checked its physical position and can stop it. Everyone is clear. The sensor may be wrong. A pulse can move the door in either direction. I will watch until it stops."
                else "Check that the doorway is clear before moving the door.") },
            confirmButton = {
                TextButton({
                    if (confirm == motion) {
                        confirm = null
                        vm.moveDoor(d, motion)
                    }
                }) { Text(if (manual) "Supervise and send ${motion.label}" else motion.label) }
            },
            dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } }
        )
    }
}

@Composable private fun CompactWled(d: SmartDevice, vm: MainViewModel, enabled: Boolean) {
    PowerRow("Power", d.power ?: d.level?.let { it > 0 }, enabled) { vm.setPower(d, it) }
    CompactSlider("Brightness", d.level?.let(EsphomeLight::brightnessToPercent), 0..100, enabled, "%") { vm.setLevel(d, EsphomeLight.percentToBrightness(it)) }
    ColorRow(rgb(d.color), enabled) { r,g,b -> vm.wledColor(d, RgbColor(r,g,b).toHex()) }
    val c = d.wledControls
    if (c != null) {
        PresetRow("Preset", c.presets, readingInt(d, "Preset"), enabled) { vm.wledApi(d, "PL", it) }
        PresetRow("Effect", c.effects, readingInt(d, "Effect"), enabled) { vm.wledApi(d, "FX", it) }
        PresetRow("Palette", c.palettes, readingInt(d, "Palette"), enabled) { vm.wledApi(d, "FP", it) }
    } else Text("Effect catalog unavailable", style = MaterialTheme.typography.labelSmall)
    Collapsible("Advanced lighting") {
        CompactSlider("Speed", readingInt(d, "Speed")?.let(EsphomeLight::brightnessToPercent), 0..100, enabled, "%") { vm.wledApi(d, "SX", EsphomeLight.percentToBrightness(it)) }
        CompactSlider("Intensity", readingInt(d, "Intensity")?.let(EsphomeLight::brightnessToPercent), 0..100, enabled, "%") { vm.wledApi(d, "IX", EsphomeLight.percentToBrightness(it)) }
        var transition by remember { mutableStateOf("0") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(transition, { transition = it.filter(Char::isDigit).take(5) }, label = { Text("Transition ms") }, modifier = Modifier.weight(1f), singleLine = true, enabled = enabled)
            TextButton({ transition.toIntOrNull()?.let { vm.wledApi(d, "TT", it) } }, enabled = enabled) { Text("Set") }
        }
    }
}

@Composable private fun CompactKasa(d: SmartDevice, vm: MainViewModel, enabled: Boolean) {
    PowerRow("Power", d.power, enabled) { vm.setPower(d, it) }
    CompactSlider("Brightness", d.level, 0..100, enabled, "%") { vm.setLevel(d, it) }
    val c = android.graphics.Color.HSVToColor(floatArrayOf((d.hue ?: 0).toFloat(), (d.saturation ?: 0).coerceIn(0,100)/100f, 1f))
    ColorRow(RgbColor(android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c)), enabled, 100) { r,g,b ->
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(android.graphics.Color.rgb(r,g,b), hsv)
        vm.kasaHsv(d, hsv[0].roundToInt(), (hsv[1]*100).roundToInt(), d.level ?: (hsv[2]*100).roundToInt())
    }
    CompactSlider("Warmth", d.colorTemperatureKelvin, 2500..6500, enabled, "K") { vm.kasaTemperature(d, it) }
    ChoiceRow("Preset", "Choose", (1..4).map { it.toString() to "Preset $it" }, enabled) { it.toIntOrNull()?.let { v -> vm.kasaPreset(d, v) } }
}

@Composable private fun CompactEsphome(d: SmartDevice, vm: MainViewModel, enabled: Boolean) {
    PowerRow("Power", d.power, enabled) { vm.setPower(d, it) }
    CompactSlider("Brightness", d.level?.let(EsphomeLight::brightnessToPercent), 0..100, enabled, "%") { vm.geoPercent(d, it) }
    if (EsphomeDiscovery.isAir(d)) {
        val standalone = EsphomeDiscovery.effects.filterNot { it == "E1.31" }
        ChoiceRow("Mode / effect", if (d.liveMode == true) "LedFx" else d.effect ?: "Choose",
            listOf("live" to "LedFx", "standalone" to "Standalone") + standalone.map { "effect:$it" to it }, enabled) {
            when (it) { "live" -> vm.airLive(d, true); "standalone" -> vm.airLive(d, false); else -> vm.geoEffect(d, it.substringAfter(':')) }
        }
        if (d.liveMode != true) ColorRow(rgb(d.color), enabled) { r,g,b -> vm.airColor(d, r,g,b) }
    } else ChoiceRow("Effect", EsphomeLight.displayLabel(d.effect),
        EsphomeLight.effects.map { it to EsphomeLight.displayLabel(it) }, enabled) { vm.geoEffect(d,it) }
}

@Composable private fun CompactSpooboola(d: SmartDevice, fixture: SpooboolaFixture, vm: MainViewModel, enabled: Boolean) {
    val fixtureKey = fixture.key(d)
    val reportedColor = fixture.color(d)
    val litColor = reportedColor?.takeIf { maxOf(it.red, it.green, it.blue) > 0 }
    LaunchedEffect(fixtureKey, litColor) {
        litColor?.let { vm.rememberSpooColor(fixtureKey, it) }
    }
    val colorEnabled = enabled && fixture.rgbChannels.all { Spooboola.available(d, it) }
    if (fixture.rgbChannels.isNotEmpty()) {
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val rememberedColor = litColor ?: vm.spooColor(fixtureKey)
                val peak = maxOf(rememberedColor.red, rememberedColor.green, rememberedColor.blue).coerceAtLeast(1)
                val swatch = RgbColor(rememberedColor.red * 255 / peak, rememberedColor.green * 255 / peak, rememberedColor.blue * 255 / peak)
                ColorRow(swatch, colorEnabled,
                    brightness = fixture.brightness(d)?.takeIf { it > 0 } ?: 100, showHex = false) { r, g, b ->
                    val color = RgbColor(r, g, b)
                    if (vm.spooChannels(d, fixture.rgbDuties(color))) vm.rememberSpooColor(fixtureKey, color)
                }
                CompactSlider("Brightness", fixture.brightness(d), 0..100, colorEnabled, "%", stacked = true) {
                    vm.rememberSpooColor(fixtureKey, rememberedColor)
                    vm.spooChannels(d, fixture.brightnessDuties(rememberedColor, it))
                }
                fixture.whiteChannel?.let { ch ->
                    SpooboolaChannel(d, vm, enabled, "White brightness", ch)
                }
            }
        }
    }
    if (fixture.monochrome.isNotEmpty()) {
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                fixture.monochrome.forEach { (label, channel) ->
                    key(channel) { SpooboolaChannel(d, vm, enabled, label, channel) }
                }
            }
        }
    }
    fixture.motorChannel?.let { ch ->
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                SpooboolaChannel(d, vm, enabled, "Motor speed", ch)
            }
        }
    }
}

@Composable private fun SpooboolaChannel(d: SmartDevice, vm: MainViewModel, enabled: Boolean, label: String, channel: Int) {
    CompactSlider(label, Spooboola.duty(d, channel)?.let { (it + 5) / 10 }, 0..100,
        enabled && Spooboola.available(d, channel), "%", stacked = true) {
        vm.spooChannels(d, mapOf(channel to it * 10))
    }
}

@Composable private fun CompactProjector(d: SmartDevice, state: AppState, vm: MainViewModel) {
    val p = d.projector ?: ProjectorState()
    val enabled = state.connection == ConnectionState.CONNECTED && state.projectorLinkAvailable && d.online && d.explicitAvailability && !state.projectorAllOffPending
    ChoiceRow("Mode", p.mode?.wireValue ?: "Not reported", ProjectorMode.entries.map { it.name to it.wireValue }, enabled) {
        vm.projectorMode(ProjectorMode.valueOf(it))
    }
    if (p.mode == ProjectorMode.MANUAL) {
        PowerRow("RGB light", p.rgb.power, enabled) { vm.projectorRgbPower(it) }
        CompactSlider("Brightness", p.rgb.brightness?.let(EsphomeLight::brightnessToPercent), 0..100, enabled, "%") { vm.projectorRgbBrightness(EsphomeLight.percentToBrightness(it)) }
        ColorRow(p.rgb.color, enabled) { r,g,b -> vm.projectorRgbColor(r,g,b) }
        HorizontalDivider()
        PowerRow("White light", p.white.power, enabled) { vm.projectorWhitePower(it) }
        CompactSlider("Brightness", p.white.brightness?.let(EsphomeLight::brightnessToPercent), 0..100, enabled, "%") { vm.projectorWhiteBrightness(EsphomeLight.percentToBrightness(it)) }
        HorizontalDivider()
        PowerRow("Motor", p.motorPower, enabled) { vm.projectorMotorPower(it) }
        CompactSlider("Speed", p.motorSpeed, 0..100, enabled, "%") { vm.projectorMotorSpeed(it) }
    } else Text(if (p.mode == ProjectorMode.STREAMING) "LedFx owns output. Select Manual to adjust channels." else "Waiting for reported mode.", style = MaterialTheme.typography.bodySmall)
    Button({ vm.projectorAllOff() }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(if (state.projectorAllOffPending) "Stopping…" else "All off") }
}

@Composable private fun CompactSettings(state: AppState, vm: MainViewModel) {
    var uri by remember(state.brokerUri) { mutableStateOf(state.brokerUri) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(uri, { uri = it }, label = { Text("MQTT broker") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Button({ vm.broker(uri) }, enabled = uri != state.brokerUri) { Text("Save & reconnect") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Show weather row", Modifier.weight(1f))
            Switch(state.dashboard.showWeather, { value -> vm.dashboard { it.copy(showWeather = value) } })
        }
        Collapsible("Diagnostics") {
            DiagnosticRow("Connection", connectionText(state))
            DiagnosticRow("Devices", state.devices.size.toString())
            DiagnosticRow("Recognized messages", state.recognizedTopics.toString())
            DiagnosticRow("Ignored messages", state.ignoredTopics.toString())
            state.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        Text("Bloodsucker ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelSmall)
    }
}

@Composable private fun KasaColorWheel(hue: Float, saturation: Float, brightness: Float, onChange: (Float, Float, Float) -> Unit) {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val currentHue by rememberUpdatedState(hue)
    val currentSaturation by rememberUpdatedState(saturation)
    val currentBrightness by rememberUpdatedState(brightness)
    val currentOnChange by rememberUpdatedState(onChange)
    fun select(position: Offset, pickerSize: IntSize) {
        KasaColorWheelGeometry.select(position, pickerSize.width, pickerSize.height, currentHue, currentSaturation, currentBrightness)
            ?.let { (nextHue, nextSaturation, nextBrightness) -> currentOnChange(nextHue, nextSaturation, nextBrightness) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // The card can be as wide as the dp viewport on a high-density phone and
        // LazyColumn items have unbounded height, so bound the wheel by the card
        // width, any finite parent height, the usable screen height and a 240dp cap.
        val wheelSize = KasaColorWheelGeometry.wheelDiameterDp(
            availableWidthDp = maxWidth.value,
            availableHeightDp = if (maxHeight.value.isFinite()) maxHeight.value else Float.POSITIVE_INFINITY,
            screenHeightDp = screenHeightDp.toFloat(),
        ).dp
        Canvas(
            Modifier.size(wheelSize).pointerInput(Unit) {
                detectTapGestures { select(it, size) }
            }.pointerInput(Unit) {
                detectDragGestures(onDragStart = { select(it, size) }) { change, _ -> select(change.position, size); change.consume() }
            }
        ) {
            val diameter = minOf(size.width, size.height)
            val center = Offset(size.width / 2f, size.height / 2f)
            val ringRadius = KasaColorWheelGeometry.ringCenterRadius(diameter)
            val ringWidth = KasaColorWheelGeometry.ringWidth(diameter)
            val ringTopLeft = Offset(center.x - ringRadius, center.y - ringRadius)
            val ringSize = Size(ringRadius * 2f, ringRadius * 2f)
            repeat(KasaColorWheelGeometry.HUE_RING_STEPS) { step ->
                val colorHue = step * 2f
                drawArc(Color.hsv(colorHue, 1f, 1f), KasaColorWheelGeometry.arcStartDegrees(colorHue), KasaColorWheelGeometry.HUE_RING_STEP_DEGREES, false, ringTopLeft, ringSize, style = Stroke(ringWidth))
            }
            val half = KasaColorWheelGeometry.fieldHalf(diameter)
            val topLeft = Offset(center.x - half, center.y - half)
            val fieldSize = Size(half * 2f, half * 2f)
            drawRect(Brush.horizontalGradient(listOf(Color.White, Color.hsv(hue, 1f, 1f)), startX = topLeft.x, endX = topLeft.x + fieldSize.width), topLeft, fieldSize)
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = topLeft.y, endY = topLeft.y + fieldSize.height), topLeft, fieldSize)
            val hueAngle = KasaColorWheelGeometry.markerRadians(hue)
            val ringMarker = Offset(center.x + cos(hueAngle) * ringRadius, center.y + sin(hueAngle) * ringRadius)
            drawCircle(Color.White, ringWidth * KasaColorWheelGeometry.RING_MARKER_RADIUS_FRACTION, ringMarker, style = Stroke(ringWidth * KasaColorWheelGeometry.RING_MARKER_STROKE_FRACTION))
            val marker = KasaColorWheelGeometry.fieldMarker(topLeft, fieldSize.width, saturation, brightness)
            val fieldMarkerRadius = minOf(9.dp.toPx(), diameter * .05f).coerceAtLeast(2.dp.toPx())
            val fieldMarkerStroke = minOf(3.dp.toPx(), diameter * .018f).coerceAtLeast(1.dp.toPx())
            drawCircle(Color.White, fieldMarkerRadius, marker, style = Stroke(fieldMarkerStroke))
            drawCircle(Color.Black, (fieldMarkerRadius * 4f / 3f).coerceAtMost(12.dp.toPx()), marker, style = Stroke((fieldMarkerStroke / 3f).coerceAtLeast(1.dp.toPx())))
        }
    }
}

@Composable private fun DiagnosticRow(label: String, value: String) { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant); Text(value, fontWeight = FontWeight.SemiBold) } }
private fun connectionText(s: AppState) = when (s.connection) {
    ConnectionState.CONNECTED -> "Connected to ${s.brokerUri.removePrefix("tcp://").removePrefix("ssl://").removePrefix("tls://")}"
    ConnectionState.CONNECTING -> if (s.lastError == null) "Connecting…" else "Reconnecting…"
}
private fun freshness(d: SmartDevice): String { if (!d.online) return "Offline"; if (d.lastSeen <= 0L) return "Last seen unknown"; val mins = (System.currentTimeMillis() - d.lastSeen) / 60_000; return when { mins < 1 -> "Just now"; mins < 60 -> "$mins min ago"; else -> "Stale" } }
private fun kindIcon(k: DeviceKind) = when (k) { DeviceKind.GARAGE_DOOR -> Icons.Outlined.Garage; DeviceKind.WLED, DeviceKind.KASA, DeviceKind.ESPHOME, DeviceKind.SPOOBOOLA -> Icons.Outlined.Lightbulb; DeviceKind.PROJECTOR -> Icons.Outlined.Videocam; DeviceKind.GOVEE -> Icons.Outlined.Thermostat; DeviceKind.MATTER -> Icons.Outlined.Air; DeviceKind.SWITCH -> Icons.Outlined.ToggleOn; DeviceKind.WEATHER -> Icons.Outlined.WbSunny; DeviceKind.SENSOR -> Icons.Outlined.Sensors; DeviceKind.WAKE -> Icons.Outlined.Computer; DeviceKind.CONTROL -> Icons.Outlined.Tune }
private fun kindColor(k: DeviceKind) = when (k) { DeviceKind.GARAGE_DOOR -> Color(0xFF2563EB); DeviceKind.WLED -> Color(0xFFFF8A34); DeviceKind.KASA -> Color(0xFFFF8A34); DeviceKind.ESPHOME -> Color(0xFFF59E0B); DeviceKind.PROJECTOR -> Color(0xFF7C3AED); DeviceKind.SPOOBOOLA -> Color(0xFF7C3AED); DeviceKind.GOVEE -> Color(0xFF0D9488); DeviceKind.MATTER -> Color(0xFF7C3AED); DeviceKind.SWITCH -> Color(0xFF2563EB); DeviceKind.WEATHER -> Color(0xFFE9A700); DeviceKind.SENSOR -> Color(0xFF0891B2); DeviceKind.WAKE -> Color(0xFF475569); DeviceKind.CONTROL -> Color(0xFFDB2777) }

@Composable private fun BloodsuckerTheme(content: @Composable () -> Unit) { val dark = androidx.compose.foundation.isSystemInDarkTheme(); MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = Color(0xFFFF8298), onPrimary = Color(0xFF570017), primaryContainer = Color(0xFF850C31), onPrimaryContainer = Color(0xFFFFD9DF), secondary = Color(0xFFB5C8E1), background = Color(0xFF141119), surface = Color(0xFF19151E)) else lightColorScheme(primary = Color(0xFFB41539), onPrimary = Color.White, primaryContainer = Color(0xFFFFD9DF), onPrimaryContainer = Color(0xFF42000E), secondary = Color(0xFF495E79), background = Color(0xFFFFF8FA), surface = Color(0xFFFFF8FA)), typography = Typography(), content = content) }
