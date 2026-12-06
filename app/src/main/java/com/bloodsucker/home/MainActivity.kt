package com.bloodsucker.home

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.bloodsucker.home.data.DeviceSearch
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.bloodsucker.home.data.EsphomeLight
import com.bloodsucker.home.data.EsphomeDiscovery
import com.bloodsucker.home.data.HomeRepository
import com.bloodsucker.home.data.ProjectorH801
import com.bloodsucker.home.model.*
import com.bloodsucker.home.ui.KasaColorWheelGeometry
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); enableEdgeToEdge(); setContent { BloodsuckerTheme { App() } } }
}

class MainViewModel(private val repository: HomeRepository) : androidx.lifecycle.ViewModel() {
    val state = repository.state
    private val tracker = AvailabilityTracker()
    private val visibleAvailability = MutableStateFlow(tracker.sample(state.value, SystemClock.elapsedRealtime()))
    internal val availability = visibleAvailability.asStateFlow()
    init {
        viewModelScope.launch {
            while (isActive) {
                visibleAvailability.value = tracker.sample(state.value, SystemClock.elapsedRealtime())
                delay(200L)
            }
        }
    }
    fun moveDevice(key: String, direction: Int) = repository.moveDevice(key, direction)
    fun resetDeviceOrder() = repository.resetDeviceOrder()
    fun setPower(d: SmartDevice, on: Boolean) = repository.setPower(d, on)
    fun setLevel(d: SmartDevice, value: Int) = repository.setLevel(d, value)
    fun geoPercent(d: SmartDevice, percent: Int) = repository.setEsphomePercent(d, percent)
    fun geoEffect(d: SmartDevice, effect: String) = repository.setEsphomeEffect(d, effect)
    fun airColor(d: SmartDevice, r: Int, g: Int, b: Int) = repository.setAirColor(d, r, g, b)
    fun airLive(d: SmartDevice, on: Boolean) = repository.setAirLive(d, on)
    fun projectorRgbPower(on: Boolean) = repository.setProjectorRgbPower(on)
    fun projectorRgbBrightness(brightness: Int) = repository.setProjectorRgbBrightness(brightness)
    fun projectorRgbColor(red: Int, green: Int, blue: Int) = repository.setProjectorRgbColor(red, green, blue)
    fun projectorWhitePower(on: Boolean) = repository.setProjectorWhitePower(on)
    fun projectorWhiteBrightness(brightness: Int) = repository.setProjectorWhiteBrightness(brightness)
    fun projectorMotorPower(on: Boolean) = repository.setProjectorMotorPower(on)
    fun projectorMotorSpeed(speed: Int) = repository.setProjectorMotorSpeed(speed)
    fun projectorMode(mode: ProjectorMode) = repository.setProjectorMode(mode)
    fun projectorAllOff() = repository.projectorAllOff()
    fun wake(d: SmartDevice) = repository.wake(d)
    fun wledApi(d: SmartDevice, prefix: String, value: Int) = repository.wledApi(d, prefix, value)
    fun wledColor(d: SmartDevice, color: String) = repository.setWledColor(d, color)
    fun kasaHsv(d: SmartDevice, hue: Int, saturation: Int, brightness: Int) = repository.setKasaHsv(d, hue, saturation, brightness)
    fun kasaTemperature(d: SmartDevice, kelvin: Int) = repository.setKasaColorTemperature(d, kelvin)
    fun kasaPreset(d: SmartDevice, preset: Int) = repository.setKasaPreset(d, preset)
    fun generic(d: SmartDevice, value: String) = repository.setGeneric(d, value)
    fun favorite(d: SmartDevice) = repository.toggleFavorite(d.key)
    fun alias(d: SmartDevice, name: String, room: String) = repository.setAlias(d.key, name, room)
    fun broker(uri: String) = repository.setBroker(uri)
    fun reconnect() = repository.connect()
}

@Composable private fun model(): MainViewModel {
    val app = LocalContext.current.applicationContext as BloodsuckerApp
    return viewModel(factory = object : androidx.lifecycle.ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>) = MainViewModel(app.repository) as T
    })
}

private val LocalAvailability = compositionLocalOf { AvailabilityPresentation() }
@Composable private fun shownOnline(device: SmartDevice): Boolean =
    LocalAvailability.current.devices[device.key] ?: device.online

private enum class Tab(val title: String, val icon: ImageVector) { HOME("Home", Icons.Outlined.Home), LIGHTS("Lights", Icons.Outlined.Lightbulb), CLIMATE("Climate", Icons.Outlined.Thermostat), DEVICES("Devices", Icons.Outlined.Devices), SETTINGS("Settings", Icons.Outlined.Settings) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun App(vm: MainViewModel = model()) {
    val state by vm.state.collectAsStateWithLifecycle(); var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    fun closeSearch() { searchOpen = false; searchQuery = "" }
    BackHandler(enabled = searchOpen) { closeSearch() }
    val availability by vm.availability.collectAsStateWithLifecycle()
    val displayConnection = if (availability.brokerOnline) ConnectionState.CONNECTED else state.connection
    CompositionLocalProvider(LocalAvailability provides availability) {
    Scaffold(
        topBar = {
            if (searchOpen) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                TopAppBar(
                    navigationIcon = { IconButton({ closeSearch() }) { Icon(Icons.Default.ArrowBack, "Close search") } },
                    title = {
                        OutlinedTextField(
                            value = searchQuery, onValueChange = { searchQuery = it },
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            placeholder = { Text("Search all devices") }, singleLine = true,
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) IconButton({ searchQuery = "" }) { Icon(Icons.Default.Close, "Clear search") }
                            }
                        )
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text(tab.title, fontWeight = FontWeight.Bold)
                            Text(connectionText(state.copy(connection = displayConnection)), style = MaterialTheme.typography.labelSmall, color = connectionColor(displayConnection))
                        }
                    },
                    actions = {
                        IconButton({ searchOpen = true }) { Icon(Icons.Default.Search, "Search all devices") }
                        if (displayConnection != ConnectionState.CONNECTED) IconButton(vm::reconnect) { Icon(Icons.Default.Refresh, "Reconnect") }
                    }
                )
            }
        },
        bottomBar = { if (!searchOpen) NavigationBar { Tab.entries.forEach { item -> NavigationBarItem(selected = tab == item, onClick = { tab = item }, icon = { Icon(item.icon, null) }, label = { Text(item.title, maxLines = 1) }) } } }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (searchOpen) {
                GlobalSearchScreen(state, vm, searchQuery)
            } else when (tab) {
                Tab.HOME -> HomeScreen(state, vm)
                Tab.LIGHTS -> DeviceList(state.devices.filter { it.kind == DeviceKind.WLED || it.kind == DeviceKind.KASA || it.kind == DeviceKind.ESPHOME }, "No lights yet", vm, state.connection == ConnectionState.CONNECTED)
                Tab.CLIMATE -> ClimateScreen(state, vm)
                Tab.DEVICES -> DeviceList(state.devices.filter { it.kind in setOf(DeviceKind.SWITCH, DeviceKind.MATTER, DeviceKind.WAKE, DeviceKind.CONTROL, DeviceKind.PROJECTOR) }, "No controllable devices yet", vm, state.connection == ConnectionState.CONNECTED)
                Tab.SETTINGS -> SettingsScreen(state, vm)
            }
        }
    }
    }
}

@Composable private fun GlobalSearchScreen(state: AppState, vm: MainViewModel, query: String) {
    val matches = remember(state.devices, query) { DeviceSearch.filter(state.devices, query) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item { SectionTitle("All devices", "${matches.size} of ${state.devices.size} devices") }
        if (matches.isEmpty()) {
            item { EmptyPanel(Icons.Default.Search, if (state.devices.isEmpty()) "No devices discovered yet" else "No matching devices") }
        }
        items(matches, key = { it.key }) { DeviceCard(it, vm, state.connection == ConnectionState.CONNECTED) }
    }
}

@Composable private fun HomeScreen(state: AppState, vm: MainViewModel) {
    val weather = state.devices.firstOrNull { it.kind == DeviceKind.WEATHER }
    val favorites = state.devices.filter { it.favorite }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            ElevatedCard(colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Outlined.WbSunny, null, Modifier.size(32.dp)); Spacer(Modifier.width(12.dp)); Column { Text(weather?.readings?.firstOrNull { it.label == "Temperature f" }?.value ?: "Home", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold); Text(weather?.readings?.firstOrNull { it.label == "Condition" }?.value ?: "Your home at a glance") } }
                    if (weather != null) { Spacer(Modifier.height(14.dp)); ReadingGrid(weather.readings.take(6)) }
                }
            }
        }
        item { SectionTitle("Favorites", if (favorites.isEmpty()) "Tap the star on a device to pin it here" else "Your everyday controls") }
        if (favorites.isEmpty()) item { EmptyPanel(Icons.Outlined.StarOutline, "Nothing pinned yet") } else items(favorites, key = { it.key }) { DeviceCard(it, vm, state.connection == ConnectionState.CONNECTED) }
        item { SectionTitle("Devices", "${state.devices.size} discovered devices · stable order") }
        items(state.devices.filterNot { it.favorite }, key = { "device:${it.key}" }) { DeviceCard(it, vm, state.connection == ConnectionState.CONNECTED) }
    }
}

@Composable private fun ClimateScreen(state: AppState, vm: MainViewModel) {
    val devices = state.devices.filter { it.kind in setOf(DeviceKind.GOVEE, DeviceKind.WEATHER, DeviceKind.SENSOR) || EsphomeDiscovery.isAir(it) || (it.kind == DeviceKind.MATTER && it.readings.any { r -> r.label in setOf("Temperature", "Humidity", "Air quality") }) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (state.forecasts.isNotEmpty()) { item { SectionTitle("Forecast", "Automatically discovered") }; item { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { state.forecasts.take(3).forEach { f -> ElevatedCard(Modifier.weight(1f)) { Column(Modifier.padding(12.dp)) { Text(f.date.ifBlank { "Day ${f.index + 1}" }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold); Spacer(Modifier.height(8.dp)); Text("${f.high}° / ${f.low}°", style = MaterialTheme.typography.titleMedium); if (f.sunrise.isNotBlank()) Text("↑ ${f.sunrise}", style = MaterialTheme.typography.labelSmall) } } } } }
        }
        if (devices.isEmpty()) item { EmptyPanel(Icons.Outlined.Thermostat, "Waiting for climate data") }
        items(devices, key = { it.key }) { DeviceCard(it, vm, state.connection == ConnectionState.CONNECTED) }
    }
}

@Composable private fun DeviceList(devices: List<SmartDevice>, empty: String, vm: MainViewModel, connected: Boolean) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (devices.isEmpty()) item { EmptyPanel(Icons.Outlined.SensorsOff, empty) }
        items(devices, key = { it.key }) { DeviceCard(it, vm, connected) }
    }
}

@Composable private fun DeviceCard(device: SmartDevice, vm: MainViewModel, connected: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }; var edit by remember { mutableStateOf(false) }
    val displayOnline = shownOnline(device)
    ElevatedCard(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.elevatedCardColors(containerColor = if (!displayOnline) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .65f) else MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = RoundedCornerShape(14.dp), color = kindColor(device.kind).copy(alpha = .14f), modifier = Modifier.size(48.dp)) { Box(contentAlignment = Alignment.Center) { Icon(kindIcon(device.kind), null, tint = kindColor(device.kind)) } }
                    Spacer(Modifier.width(12.dp)); Column { Text(device.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold); Text(listOf(device.room, freshness(device.copy(online = displayOnline))).filter(String::isNotBlank).joinToString(" • "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                IconButton({ vm.favorite(device) }) { Icon(if (device.favorite) Icons.Default.Star else Icons.Outlined.StarOutline, "Favorite", tint = if (device.favorite) MaterialTheme.colorScheme.tertiary else LocalContentColor.current) }
                if (device.kind !in setOf(DeviceKind.MATTER, DeviceKind.CONTROL, DeviceKind.PROJECTOR)) device.power?.let { checked ->
                    Switch(checked = checked, onCheckedChange = { vm.setPower(device, it) }, enabled = if (device.kind == DeviceKind.ESPHOME) connected && device.online else true)
                }
            }
            if (device.readings.isNotEmpty()) { Spacer(Modifier.height(12.dp)); ReadingGrid(device.readings.take(6)) }
            if (device.kind == DeviceKind.MATTER && device.power != null) {
                Spacer(Modifier.height(12.dp))
                FilledTonalButton(
                    onClick = {
                        if (BuildConfig.DEBUG) Log.d("BloodsuckerInput", "purifier control clicked")
                        vm.setPower(device, !device.power)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.PowerSettingsNew, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (device.power) "Turn purifier off" else "Turn purifier on")
                }
            }
            if (device.kind == DeviceKind.CONTROL) {
                Spacer(Modifier.height(12.dp))
                GenericControlPanel(device, vm)
            }
            if (!device.supported) { Spacer(Modifier.height(10.dp)); Text("Identified, but this model's measurements aren't decoded yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            AnimatedVisibility(expanded) {
                Column {
                    HorizontalDivider(Modifier.padding(vertical = 12.dp))
                    if (device.kind == DeviceKind.WLED) WledPanel(device, vm)
                    else if (device.kind == DeviceKind.KASA) KasaPanel(device, vm)
                    else if (EsphomeDiscovery.isAir(device)) AirPurifierPanel(device, vm, connected && device.online)
                    else if (device.kind == DeviceKind.ESPHOME) GeoLightPanel(device, vm, connected && device.online)
                    else if (device.kind == DeviceKind.PROJECTOR) ProjectorPanel(device, vm)
                    else device.level?.let { current ->
                        Text("Fan speed", style = MaterialTheme.typography.labelLarge)
                        var slider by remember(current) { mutableFloatStateOf(current.toFloat()) }
                        Slider(slider, { slider = it }, onValueChangeFinished = { vm.setLevel(device, slider.toInt()) }, valueRange = 0f..100f)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (device.kind == DeviceKind.WAKE) Button({ vm.wake(device) }) { Icon(Icons.Default.PowerSettingsNew, null); Spacer(Modifier.width(6.dp)); Text("Wake") }
                        TextButton({ edit = true }) { Icon(Icons.Outlined.Edit, null); Spacer(Modifier.width(4.dp)); Text("Name & room") }
                    }
                }
            }
        }
    }
    if (edit) EditDialog(device, { edit = false }) { name, room -> vm.alias(device, name, room); edit = false }
}

@Composable private fun GenericControlPanel(device: SmartDevice, vm: MainViewModel) {
    when {
        device.controlType == "switch" || device.controlType == "scroll-power" -> {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton({ vm.generic(device, "on") }, Modifier.weight(1f)) { Text("On") }
                FilledTonalButton({ vm.generic(device, "off") }, Modifier.weight(1f)) { Text("Off") }
            }
        }
        device.controlType == "light" -> {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton({ vm.generic(device, "on") }, Modifier.weight(1f)) { Text("On") }
                FilledTonalButton({ vm.generic(device, "off") }, Modifier.weight(1f)) { Text("Off") }
            }
            var brightness by remember(device.level) { mutableFloatStateOf((device.level ?: 255).toFloat()) }
            Text("Brightness ${brightness.toInt()}", style = MaterialTheme.typography.labelLarge)
            Slider(brightness, { brightness = it }, onValueChangeFinished = { vm.generic(device, brightness.toInt().toString()) }, valueRange = 0f..255f)
        }
        device.controlType.contains("brightness") || device.controlType.contains("speed") -> {
            val max = if (device.controlType.startsWith("flex-")) 100f else 255f
            var value by remember(device.numericValue) { mutableFloatStateOf((device.numericValue ?: 0.0).toFloat().coerceIn(0f, max)) }
            Text("Value ${value.toInt()}", style = MaterialTheme.typography.labelLarge)
            Slider(value, { value = it }, onValueChangeFinished = { vm.generic(device, value.toInt().toString()) }, valueRange = 0f..max)
        }
        device.controlType == "number" -> {
            var value by remember(device.numericValue) { mutableStateOf(device.numericValue?.toString() ?: "") }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value, { value = it.filter { c -> c.isDigit() || c in ".-" } }, label = { Text("Value") }, singleLine = true, modifier = Modifier.weight(1f))
                Button({ value.toDoubleOrNull()?.let { vm.generic(device, value) } }) { Text("Apply") }
            }
        }
        device.controlType.contains("color") -> {
            var value by remember(device.color) { mutableStateOf(device.color ?: "#FFFFFF") }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value, { value = it.take(7) }, label = { Text("RGB color") }, singleLine = true, modifier = Modifier.weight(1f))
                Button({ if (value.matches(Regex("#[0-9a-fA-F]{6}"))) vm.generic(device, value) }) { Text("Apply") }
            }
        }
        device.controlType.contains("text") -> {
            var value by remember { mutableStateOf("") }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value, { value = it.take(240) }, label = { Text("Text to display") }, modifier = Modifier.weight(1f))
                Button({ if (value.isNotBlank()) vm.generic(device, value) }) { Text("Send") }
            }
        }
        else -> Text("Control type: ${device.controlType}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun WledPanel(device: SmartDevice, vm: MainViewModel) {
    Text("Power", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ vm.setPower(device, true) }) { Text("On") }
        FilledTonalButton({ vm.setPower(device, false) }) { Text("Off") }
    }
    Spacer(Modifier.height(8.dp))
    val brightness = device.level ?: 255
    var level by remember(brightness) { mutableFloatStateOf(brightness.toFloat()) }
    Text("Brightness ${level.toInt()}", style = MaterialTheme.typography.labelLarge)
    Slider(level, { level = it }, onValueChangeFinished = { vm.setLevel(device, level.toInt()) }, valueRange = 0f..255f)
    var color by remember(device.color) { mutableStateOf(device.color?.let { "#${it.takeLast(6)}" } ?: "#FFFFFF") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(color, { color = it.take(7) }, label = { Text("RGB color") }, singleLine = true, modifier = Modifier.weight(1f))
        Button({ vm.wledColor(device, color) }) { Text("Apply") }
    }
    val controls = device.wledControls
    if (controls == null) Text("Loading effect names…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    else {
        val currentEffect = readingInt(device, "Effect")
        val currentPalette = readingInt(device, "Palette")
        val currentPreset = readingInt(device, "Preset")
        PrettyPicker("Effect", controls.effects, currentEffect) { vm.wledApi(device, "FX", it) }
        PrettyPicker("Palette", controls.palettes, currentPalette) { vm.wledApi(device, "FP", it) }
        PrettyPicker("Preset", controls.presets, currentPreset) { vm.wledApi(device, "PL", it) }
    }
    WledSlider("Speed", readingInt(device, "Speed") ?: 128) { vm.wledApi(device, "SX", it) }
    WledSlider("Intensity", readingInt(device, "Intensity") ?: 128) { vm.wledApi(device, "IX", it) }
    var transition by remember { mutableStateOf("0") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(transition, { transition = it.filter(Char::isDigit).take(5) }, label = { Text("Transition ms") }, singleLine = true, modifier = Modifier.weight(1f))
        Button({ transition.toIntOrNull()?.let { vm.wledApi(device, "TT", it) } }) { Text("Apply") }
    }
}

@Composable private fun KasaPanel(device: SmartDevice, vm: MainViewModel) {
    Text("Power", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ vm.setPower(device, true) }) { Text("On") }
        FilledTonalButton({ vm.setPower(device, false) }) { Text("Off") }
    }
    Spacer(Modifier.height(8.dp))
    var brightness by remember(device.level) { mutableFloatStateOf((device.level ?: 100).toFloat()) }
    Text("Brightness ${brightness.toInt()}", style = MaterialTheme.typography.labelLarge)
    Slider(brightness, { brightness = it }, onValueChangeFinished = { vm.setLevel(device, brightness.toInt()) }, valueRange = 0f..100f)
    var temperature by remember(device.colorTemperatureKelvin) { mutableFloatStateOf((device.colorTemperatureKelvin ?: 2700).toFloat()) }
    Text("Color temperature ${temperature.toInt()} K", style = MaterialTheme.typography.labelLarge)
    Slider(temperature, { temperature = it }, onValueChangeFinished = { vm.kasaTemperature(device, temperature.toInt()) }, valueRange = 2500f..6500f)
    var hue by remember(device.hue) { mutableFloatStateOf((device.hue ?: 0).toFloat()) }
    var saturation by remember(device.saturation) { mutableFloatStateOf((device.saturation ?: 0).toFloat()) }
    var hsvBrightness by remember(device.level) { mutableFloatStateOf((device.level ?: 100).toFloat()) }
    Text("Color", style = MaterialTheme.typography.labelLarge)
    KasaColorWheel(hue, saturation, hsvBrightness) { nextHue, nextSaturation, nextBrightness ->
        hue = nextHue; saturation = nextSaturation; hsvBrightness = nextBrightness
    }
    FilledTonalButton({ vm.kasaHsv(device, hue.toInt(), saturation.toInt(), hsvBrightness.toInt()) }, modifier = Modifier.fillMaxWidth()) { Text("Apply color") }
    Spacer(Modifier.height(8.dp))
    Text("Light presets", style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (1..2).forEach { preset -> OutlinedButton({ vm.kasaPreset(device, preset) }, Modifier.weight(1f)) { Text("Light preset $preset") } }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (3..4).forEach { preset -> OutlinedButton({ vm.kasaPreset(device, preset) }, Modifier.weight(1f)) { Text("Light preset $preset") } }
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

@Composable private fun AirPurifierPanel(device: SmartDevice, vm: MainViewModel, enabled: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ vm.setPower(device, true) }, enabled = enabled) { Text("Light on") }
        FilledTonalButton({ vm.setPower(device, false) }, enabled = enabled) { Text("Light off") }
    }
    Text("LedFx / E1.31: " + when (device.liveMode) { true -> "On"; false -> "Off"; null -> "Not reported" })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ vm.airLive(device, true) }, enabled = enabled) { Text("Live mode") }
        FilledTonalButton({ vm.airLive(device, false) }, enabled = enabled) { Text("Standalone") }
    }
    var brightness by remember(device.level) { mutableFloatStateOf(EsphomeLight.brightnessToPercent(device.level ?: 0).toFloat()) }
    Text(if (device.level == null) "Brightness not reported" else "Brightness ${brightness.roundToInt()}%")
    Slider(brightness, { brightness = it }, enabled = enabled, onValueChangeFinished = { vm.geoPercent(device, brightness.roundToInt()) }, valueRange = 0f..100f)
    val rgb = device.color?.removePrefix("#")?.toIntOrNull(16)?.let { RgbColor(it shr 16 and 255, it shr 8 and 255, it and 255) }
    ProjectorColorPicker(ProjectorLight(color = rgb), enabled) { r, g, b -> vm.airColor(device, r, g, b) }
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text("Effect: " + (device.effect ?: "Not reported"))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            EsphomeDiscovery.effects.forEach { effect ->
                DropdownMenuItem(text = { Text(effect) }, onClick = { open = false; vm.geoEffect(device, effect) }, enabled = enabled)
            }
        }
    }
    if (device.readings.isNotEmpty()) {
        Text("Sensors and diagnostics", style = MaterialTheme.typography.labelLarge)
        ReadingGrid(device.readings)
    }
}

@Composable private fun GeoLightPanel(device: SmartDevice, vm: MainViewModel, enabled: Boolean) {
    Text("Power", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ vm.setPower(device, true) }, enabled = enabled) { Text("On") }
        FilledTonalButton({ vm.setPower(device, false) }, enabled = enabled) { Text("Off") }
    }
    Spacer(Modifier.height(8.dp))
    val reportedLevel = device.level
    val initialPercent = if (reportedLevel != null) EsphomeLight.brightnessToPercent(reportedLevel) else 0
    var brightPercent by remember(reportedLevel) { mutableFloatStateOf(initialPercent.toFloat()) }
    var sliderUsed by remember(reportedLevel) { mutableStateOf(false) }
    Text(if (reportedLevel != null || sliderUsed) "Brightness ${brightPercent.roundToInt()}%" else "Brightness not reported", style = MaterialTheme.typography.labelLarge)
    Slider(brightPercent, { sliderUsed = true; brightPercent = it }, enabled = enabled, onValueChangeFinished = { vm.geoPercent(device, brightPercent.roundToInt()) }, valueRange = 0f..100f)
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text("Active effect", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.weight(1f))
        if (EsphomeLight.isFlameEffect(device.effect)) { Text("🔥", style = MaterialTheme.typography.labelSmall); Spacer(Modifier.width(4.dp)) }
        Text(EsphomeLight.displayLabel(device.effect), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
    var effectOpen by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ effectOpen = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text("Effect: ${EsphomeLight.displayLabel(device.effect)}", modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.ArrowDropDown, null)
        }
        DropdownMenu(expanded = effectOpen, onDismissRequest = { effectOpen = false }) {
            EsphomeLight.effects.forEach { option ->
                DropdownMenuItem(text = { Text(EsphomeLight.displayLabel(option)) }, onClick = { effectOpen = false; vm.geoEffect(device, option) }, enabled = enabled)
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    val displayOnline = shownOnline(device)
    Text(if (displayOnline) "Online" else "Offline", style = MaterialTheme.typography.labelSmall, color = if (displayOnline) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error)
}

@Composable private fun ProjectorPanel(device: SmartDevice, vm: MainViewModel) {
    val appState by vm.state.collectAsStateWithLifecycle()
    val projector = device.projector ?: ProjectorState()
    val available = device.explicitAvailability && device.online && appState.projectorLinkAvailable
    val displayOnline = shownOnline(device)
    val enabled = appState.connection == ConnectionState.CONNECTED && available
    val pending = appState.projectorAllOffPending
    // Mode switching and all-off stay reachable; RGB/white/motor commands are Manual only.
    val manualControlsEnabled = enabled && !pending && projector.mode == ProjectorMode.MANUAL
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("H801 projector", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    displayOnline -> "Online • reported"
                    !device.explicitAvailability -> "Waiting for availability"
                    else -> "Offline"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (displayOnline) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
            )
        }
        Text("Mode", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProjectorMode.entries.forEach { mode ->
                FilterChip(
                    selected = projector.mode == mode,
                    onClick = { vm.projectorMode(mode) },
                    enabled = enabled && !pending,
                    label = { Text(mode.wireValue) }
                )
            }
        }
        Text("Owner: ${ProjectorH801.owner(projector.mode)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (projector.mode != ProjectorMode.MANUAL) {
            Text(
                if (projector.mode == null) "RGB, white and motor controls are disabled until the mode is reported."
                else "RGB, white and motor controls are disabled while Streaming.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        ProjectorLightControls("RGB light", projector.rgb, manualControlsEnabled, vm::projectorRgbPower, vm::projectorRgbBrightness)
        ProjectorColorPicker(projector.rgb, manualControlsEnabled, vm::projectorRgbColor)
        ProjectorLightControls("White light", projector.white, manualControlsEnabled, vm::projectorWhitePower, vm::projectorWhiteBrightness)
        ProjectorMotorControls(projector, manualControlsEnabled, vm::projectorMotorPower, vm::projectorMotorSpeed)
        Button(
            onClick = vm::projectorAllOff,
            enabled = enabled && !pending,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.PowerSettingsNew, null)
            Spacer(Modifier.width(8.dp))
            Text(if (pending) "Waiting for Manual mode…" else "All off (Motor + lights)")
        }
        Text(
            "All off sends a native Manual command, waits for the firmware to report Manual, then stops the motor and both lights. LedFx's three independent E1.31 universes are not changed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable private fun ProjectorLightControls(
    title: String,
    light: ProjectorLight,
    enabled: Boolean,
    onPower: (Boolean) -> Unit,
    onBrightness: (Int) -> Unit
) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            when (light.power) { true -> "Reported on"; false -> "Reported off"; null -> "Power not reported" },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
        FilledTonalButton({ onPower(true) }, enabled = enabled) { Text("On") }
        Spacer(Modifier.width(8.dp))
        FilledTonalButton({ onPower(false) }, enabled = enabled) { Text("Off") }
    }
    val reported = light.brightness
    var moved by remember(reported) { mutableStateOf(false) }
    var brightness by remember(reported) { mutableFloatStateOf((reported ?: 0).toFloat()) }
    Text(
        if (reported != null || moved) "Brightness ${brightness.roundToInt()} / 255" else "Brightness not reported",
        style = MaterialTheme.typography.labelLarge
    )
    Slider(
        brightness,
        { moved = true; brightness = it },
        onValueChangeFinished = { onBrightness(brightness.roundToInt()) },
        valueRange = 0f..255f,
        enabled = enabled
    )
}

@Composable private fun ProjectorColorPicker(
    light: ProjectorLight,
    enabled: Boolean,
    onColor: (Int, Int, Int) -> Unit
) {
    val reported = light.color
    val initial = remember(reported) {
        val color = reported ?: RgbColor(255, 255, 255)
        FloatArray(3).also { android.graphics.Color.colorToHSV(android.graphics.Color.rgb(color.red, color.green, color.blue), it) }
    }
    // android.graphics.Color.colorToHSV returns saturation/value in 0..1, while
    // KasaColorWheel expects and reports 0..100. Keep the wheel state as percent
    // and convert only when building a Color or RGB triple.
    var hue by remember(reported) { mutableFloatStateOf(initial[0]) }
    var saturation by remember(reported) { mutableFloatStateOf(initial[1] * 100f) }
    var value by remember(reported) { mutableFloatStateOf(if (reported == null) 100f else initial[2] * 100f) }
    val saturationFraction = (saturation / 100f).coerceIn(0f, 1f)
    val valueFraction = (value / 100f).coerceIn(0f, 1f)
    val preview = Color.hsv(hue, saturationFraction, valueFraction)
    val rgb = android.graphics.Color.HSVToColor(floatArrayOf(hue, saturationFraction, valueFraction))
    val red = android.graphics.Color.red(rgb)
    val green = android.graphics.Color.green(rgb)
    val blue = android.graphics.Color.blue(rgb)
    Text("RGB colour", style = MaterialTheme.typography.labelLarge)
    Text(
        reported?.toHex() ?: "Colour not reported",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    KasaColorWheel(hue, saturation, value) { nextHue, nextSaturation, nextValue ->
        hue = nextHue; saturation = nextSaturation; value = nextValue
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(36.dp).background(preview, RoundedCornerShape(10.dp)))
        Text("#%02X%02X%02X".format(red, green, blue), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Button({ onColor(red, green, blue) }, enabled = enabled) { Text("Apply colour") }
    }
}

@Composable private fun ProjectorMotorControls(
    projector: ProjectorState,
    enabled: Boolean,
    onPower: (Boolean) -> Unit,
    onSpeed: (Int) -> Unit
) {
    Text("Motor", style = MaterialTheme.typography.labelLarge)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            when (projector.motorPower) { true -> "Reported on"; false -> "Reported off"; null -> "Power not reported" },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
        FilledTonalButton({ onPower(true) }, enabled = enabled) { Text("On") }
        Spacer(Modifier.width(8.dp))
        FilledTonalButton({ onPower(false) }, enabled = enabled) { Text("Off") }
    }
    val reported = projector.motorSpeed
    var moved by remember(reported) { mutableStateOf(false) }
    var speed by remember(reported) { mutableFloatStateOf((reported ?: 1).coerceIn(1, 100).toFloat()) }
    Text(
        when {
            reported == 0 -> "Speed 0 • motor off"
            reported != null || moved -> "Speed ${speed.roundToInt()} / 100"
            else -> "Speed not reported"
        },
        style = MaterialTheme.typography.labelLarge
    )
    Slider(
        speed,
        { moved = true; speed = it },
        onValueChangeFinished = { onSpeed(speed.roundToInt()) },
        valueRange = 1f..100f,
        enabled = enabled
    )
}

@Composable private fun WledSlider(label: String, initial: Int, send: (Int) -> Unit) {
    var value by remember(initial) { mutableFloatStateOf(initial.toFloat()) }
    Text("$label ${value.toInt()}", style = MaterialTheme.typography.labelLarge)
    Slider(value, { value = it }, onValueChangeFinished = { send(value.toInt()) }, valueRange = 0f..255f)
}

@Composable private fun PrettyPicker(label: String, options: List<NamedValue>, current: Int?, send: (Int) -> Unit) {
    if (options.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    val selected = options.firstOrNull { it.value == current }
    Box {
        OutlinedButton({ open = true }, modifier = Modifier.fillMaxWidth()) {
            Text("$label: ${selected?.name ?: "Choose…"}", modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.ArrowDropDown, null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { item -> DropdownMenuItem(text = { Text(item.name) }, onClick = { open = false; send(item.value) }) }
        }
    }
}

private fun readingInt(device: SmartDevice, label: String) = device.readings.firstOrNull { it.label == label }?.value?.toIntOrNull()

@Composable private fun ReadingGrid(readings: List<Reading>) { readings.chunked(3).forEach { row -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { row.forEach { r -> Column(Modifier.weight(1f).padding(vertical = 4.dp)) { Text(r.value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(r.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) } }; repeat(3 - row.size) { Spacer(Modifier.weight(1f)) } } } }

@Composable private fun SettingsScreen(state: AppState, vm: MainViewModel) {
    var broker by remember(state.brokerUri) { mutableStateOf(state.brokerUri) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { SectionTitle("Broker", "Local network connection") }
        item { ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { OutlinedTextField(broker, { broker = it }, label = { Text("MQTT URI") }, singleLine = true, modifier = Modifier.fillMaxWidth()); Button({ vm.broker(broker) }, enabled = broker != state.brokerUri) { Text("Save & reconnect") }; Text("Anonymous connection • QoS 0 • retained snapshot", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } } }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionTitle("Device order", "Saved locally and shared across tabs")
                }
                TextButton(onClick = vm::resetDeviceOrder) { Text("Reset") }
            }
        }
        items(state.devices, key = { "order:${it.key}" }) { device ->
            val index = state.devices.indexOfFirst { it.key == device.key }
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(device.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton({ vm.moveDevice(device.key, -1) }, enabled = index > 0) { Text("Up") }
                    TextButton({ vm.moveDevice(device.key, 1) }, enabled = index < state.devices.lastIndex) { Text("Down") }
                }
            }
        }
        item { SectionTitle("Diagnostics", "Actual connection status (no visual grace period)") }
        item { ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { DiagnosticRow("Status", connectionText(state)); DiagnosticRow("Devices", state.devices.size.toString()); DiagnosticRow("Recognized messages", state.recognizedTopics.toString()); DiagnosticRow("Ignored messages", state.ignoredTopics.toString()); state.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) } } } }
        item { Text("Bloodsucker ${BuildConfig.VERSION_NAME} • Payloads and raw topics stay out of the consumer interface.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable private fun EditDialog(d: SmartDevice, dismiss: () -> Unit, save: (String, String) -> Unit) { var name by remember { mutableStateOf(d.name) }; var room by remember { mutableStateOf(d.room) }; AlertDialog(onDismissRequest = dismiss, title = { Text("Personalize device") }, text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true); OutlinedTextField(room, { room = it }, label = { Text("Room") }, singleLine = true) } }, confirmButton = { TextButton({ save(name, room) }) { Text("Save") } }, dismissButton = { TextButton(dismiss) { Text("Cancel") } }) }
@Composable private fun SectionTitle(title: String, subtitle: String) { Column { Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold); Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
@Composable private fun EmptyPanel(icon: ImageVector, text: String) { Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .5f), RoundedCornerShape(20.dp)).padding(32.dp), contentAlignment = Alignment.Center) { Column(horizontalAlignment = Alignment.CenterHorizontally) { Icon(icon, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.height(10.dp)); Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant) } } }
@Composable private fun DiagnosticRow(label: String, value: String) { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant); Text(value, fontWeight = FontWeight.SemiBold) } }
private fun connectionText(s: AppState) = when (s.connection) { ConnectionState.CONNECTED -> "Connected to ${s.brokerUri.removePrefix("tcp://").removePrefix("ssl://")}"; ConnectionState.CONNECTING -> "Connecting…"; ConnectionState.DISCONNECTED -> "Offline" }
private fun connectionColor(s: ConnectionState) = when (s) { ConnectionState.CONNECTED -> Color(0xFF238636); ConnectionState.CONNECTING -> Color(0xFFE09F00); ConnectionState.DISCONNECTED -> Color(0xFFC53D3D) }
private fun freshness(d: SmartDevice): String { if (!d.online) return "Offline"; if (d.lastSeen <= 0L) return "Last seen unknown"; val mins = (System.currentTimeMillis() - d.lastSeen) / 60_000; return when { mins < 1 -> "Just now"; mins < 60 -> "$mins min ago"; else -> "Stale" } }
private fun kindIcon(k: DeviceKind) = when (k) { DeviceKind.WLED, DeviceKind.KASA, DeviceKind.ESPHOME -> Icons.Outlined.Lightbulb; DeviceKind.PROJECTOR -> Icons.Outlined.Videocam; DeviceKind.GOVEE -> Icons.Outlined.Thermostat; DeviceKind.MATTER -> Icons.Outlined.Air; DeviceKind.SWITCH -> Icons.Outlined.ToggleOn; DeviceKind.WEATHER -> Icons.Outlined.WbSunny; DeviceKind.SENSOR -> Icons.Outlined.Sensors; DeviceKind.WAKE -> Icons.Outlined.Computer; DeviceKind.CONTROL -> Icons.Outlined.Tune }
private fun kindColor(k: DeviceKind) = when (k) { DeviceKind.WLED -> Color(0xFFFF8A34); DeviceKind.KASA -> Color(0xFFFF8A34); DeviceKind.ESPHOME -> Color(0xFFF59E0B); DeviceKind.PROJECTOR -> Color(0xFF7C3AED); DeviceKind.GOVEE -> Color(0xFF0D9488); DeviceKind.MATTER -> Color(0xFF7C3AED); DeviceKind.SWITCH -> Color(0xFF2563EB); DeviceKind.WEATHER -> Color(0xFFE9A700); DeviceKind.SENSOR -> Color(0xFF0891B2); DeviceKind.WAKE -> Color(0xFF475569); DeviceKind.CONTROL -> Color(0xFFDB2777) }

@Composable private fun BloodsuckerTheme(content: @Composable () -> Unit) { val dark = androidx.compose.foundation.isSystemInDarkTheme(); MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = Color(0xFFFFB77B), secondary = Color(0xFF6DD6CA)) else lightColorScheme(primary = Color(0xFF8B3F00), secondary = Color(0xFF006B62), background = Color(0xFFFFF8F4)), typography = Typography(), content = content) }
