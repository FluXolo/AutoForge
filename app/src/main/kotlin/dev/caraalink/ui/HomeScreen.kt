package dev.caraalink.ui

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import dev.caraalink.R
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.connection.WirelessPhase
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.diagnostics.PerfStats
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.CarProfiles
import dev.caraalink.ui.theme.Dash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

private const val SERVER_POLL_MS = 2_000L

/** True while the screen is resumed: polls the head unit server every 2 s. */
@Composable
fun rememberServerRunning(): Boolean {
    var running by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                if (HeadUnitAutoStart.isTransitioning) {
                    delay(500L)
                    continue
                }
                running = withContext(Dispatchers.IO) { AndroidAutoServer.isRunning() }
                delay(SERVER_POLL_MS)
            }
        }
    }
    return running
}

@Composable
private fun rememberConnection(): ConnectionSnapshot {
    var snapshot by remember { mutableStateOf(ConnectionStateHolder.snapshot) }
    DisposableEffect(Unit) {
        val main = Handler(Looper.getMainLooper())
        val listener: (ConnectionSnapshot) -> Unit = { s -> main.post { snapshot = s } }
        ConnectionStateHolder.addListener(listener)
        onDispose { ConnectionStateHolder.removeListener(listener) }
    }
    return snapshot
}

/** The wordmark on screens without the settings gear. */
@Composable
fun BrandBar(modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 24.dp, vertical = 18.dp)) {
        Text(
            stringResource(R.string.app_name).uppercase(),
            color = Dash.Teal,
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 2.sp,
        )
        Byline()
    }
}

/** Starts the wireless search: the remembered car, or [address] when the driver picked one. */
fun startWireless(context: Context, address: String? = null, name: String? = null) {
    val intent = Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_START_WIRELESS)
    if (address != null) intent.putExtra(UsbLinkForegroundService.EXTRA_CAR_ADDRESS, address).putExtra(UsbLinkForegroundService.EXTRA_CAR_NAME, name)
    context.startForegroundService(intent)
}

/** Starts native QDLink wireless UDP 18463 listener (works over 2.4 GHz Hotspot / Car Wi-Fi). */
fun startWirelessQd(context: Context) {
    val intent = Intent(context, UsbLinkForegroundService::class.java)
        .setAction(UsbLinkForegroundService.ACTION_START_WIRELESS_QD)
    context.startForegroundService(intent)
}

fun openHotspotSettings(context: Context) {
    val tether = Intent().apply {
        component = ComponentName("com.android.settings", "com.android.settings.TetherSettings")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(tether) }.onFailure {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

fun openBatteryOptimizationSettings(context: Context) {
    val req = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(req) }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

private fun retryWireless(context: Context, connection: ConnectionSnapshot) {
    if (connection.wirelessProtocol?.startsWith("QDLink") == true) {
        startWirelessQd(context)
        return
    }
    val car = carToRetry(connection, AppSettings.wirelessCar(context))
    startWireless(context, car?.address, car?.name)
}

private fun stopLink(context: Context) {
    context.startService(Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_STOP))
}

private fun forceResetCarLink(context: Context) {
    context.startService(Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_FORCE_RESET_CAR_LINK))
}

@Composable
fun HomeScreen(
    onOpenSettings: () -> Unit,
    onOpenNearby: () -> Unit,
    onOpenRelay: () -> Unit,
    onOpenBetterAuto: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var manualServerOverride by remember { mutableStateOf<Boolean?>(null) }
    val polledServerRunning = rememberServerRunning()
    val serverRunning = manualServerOverride ?: polledServerRunning
    LaunchedEffect(polledServerRunning) {
        if (manualServerOverride == polledServerRunning) manualServerOverride = null
    }
    var deviceRole by remember { mutableStateOf(AppSettings.deviceRole(context)) }
    var projectionMode by remember { mutableStateOf(AppSettings.projectionMode(context)) }
    val connection = rememberConnection()
    val carConnected = connection.phase.isCarConnected()
    val isQdWifi = connection.wirelessProtocol?.startsWith("QDLink") == true
    val effectiveServerRunning = serverRunning || projectionMode == AppSettings.ProjectionMode.BETTERAUTO_COCKPIT
    val state = homeState(effectiveServerRunning, carConnected, connection.wireless)
    val searchName = carToRetry(connection, AppSettings.wirelessCar(context))?.name
    val carName = connection.carName ?: searchName ?: stringResource(R.string.state_connected)
    val alert = state == HomeState.NEEDS_TAP || state == HomeState.NOT_FOUND || state == HomeState.WIFI_OFF

    var relayState by remember { mutableStateOf(dev.caraalink.relay.RelayStateHolder.state) }
    var shizukuTick by remember { mutableIntStateOf(0) }
    var serverBusy by remember { mutableStateOf(false) }
    var ignoringBattery by remember { mutableStateOf(true) }
    var powerSaveOn by remember { mutableStateOf(dev.caraalink.service.PowerSaveGuard.isPowerSaveActive(context)) }
    var liveStats by remember { mutableStateOf("") }
    var showHealthDialog by remember { mutableStateOf(false) }
    val driveHistory by dev.caraalink.diagnostics.DriveHealthStore.history.collectAsState()
    LaunchedEffect(Unit) { dev.caraalink.diagnostics.DriveHealthStore.ensureLoaded(context) }
    val showStats = carConnected && AppSettings.showHomeLiveStats(context)

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                shizukuTick++
                deviceRole = AppSettings.deviceRole(context)
                projectionMode = AppSettings.projectionMode(context)
                val pm = context.getSystemService(PowerManager::class.java)
                ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
                powerSaveOn = pm?.isPowerSaveMode == true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        val psReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                powerSaveOn = dev.caraalink.service.PowerSaveGuard.isPowerSaveActive(context)
                shizukuTick++
            }
        }
        runCatching {
            context.registerReceiver(psReceiver, android.content.IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        }
        val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> shizukuTick++ }
        runCatching { Shizuku.addRequestPermissionResultListener(permListener) }
        val relayListener: (dev.caraalink.relay.RelayUiState) -> Unit = { relayState = it }
        dev.caraalink.relay.RelayStateHolder.addListener(relayListener)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { context.unregisterReceiver(psReceiver) }
            runCatching { Shizuku.removeRequestPermissionResultListener(permListener) }
            dev.caraalink.relay.RelayStateHolder.removeListener(relayListener)
        }
    }
    LaunchedEffect(showStats) {
        if (!showStats) {
            liveStats = ""
        } else {
            while (true) {
                liveStats = PerfStats.summary()
                delay(1_000L)
            }
        }
    }
    val shizukuStatus = remember(shizukuTick) { HeadUnitAutoStart.status(context) }
    val shizukuReadyNow = remember(shizukuTick) { HeadUnitAutoStart.isShizukuReady() }
    val preFlightReport = remember(shizukuTick, serverRunning, ignoringBattery, powerSaveOn, deviceRole, relayState, connection.phase) {
        dev.caraalink.diagnostics.PreFlightChecker.evaluate(context, serverRunningOverride = serverRunning)
    }

    Column(
        Modifier
            .fillMaxSize()
            .dashGlow(
                when {
                    alert -> Dash.GlowAmber
                    state == HomeState.READY -> Dash.GlowIdle
                    else -> Dash.GlowTeal
                },
            )
            .systemBarsPadding(),
    ) {
        DashTopBar(onOpenSettings)

        // 1-Tap Head Unit Server / BetterAuto Cockpit Card
        if (deviceRole != AppSettings.DeviceRole.CAR_DONGLE) {
            if (projectionMode == AppSettings.ProjectionMode.BETTERAUTO_COCKPIT) {
                BetterAutoActiveCard(
                    onPreview = {
                        context.startActivity(Intent(context, dev.caraalink.betterauto.BetterAutoPreviewActivity::class.java))
                    },
                    onConfigure = onOpenBetterAuto,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            } else {
                HeadUnitServerCard(
                    running = serverRunning,
                    busy = serverBusy,
                    shizukuReady = shizukuReadyNow,
                    shizukuStatus = shizukuStatus,
                    onToggle = {
                        if (serverBusy) return@HeadUnitServerCard
                        if (!HeadUnitAutoStart.isShizukuReady()) {
                            if (HeadUnitAutoStart.requestPermission()) {
                                shizukuTick++
                            } else {
                                AndroidAutoServer.openSettings(context)
                            }
                            return@HeadUnitServerCard
                        }
                        serverBusy = true
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                if (serverRunning) {
                                    HeadUnitAutoStart.stopManual(context)
                                } else {
                                    HeadUnitAutoStart.startManual(context)
                                }
                            }
                            manualServerOverride = res.running
                            serverBusy = false
                            shizukuTick++
                            Toast.makeText(context, res.detail, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onCardClick = {
                        when (shizukuStatus) {
                            HeadUnitAutoStart.Status.NEEDS_PERMISSION -> {
                                HeadUnitAutoStart.requestPermission()
                                shizukuTick++
                            }
                            HeadUnitAutoStart.Status.SHIZUKU_NOT_RUNNING,
                            HeadUnitAutoStart.Status.SHIZUKU_TOO_OLD -> {
                                context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let {
                                    context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } ?: onOpenSettings()
                            }
                            else -> onOpenSettings()
                        }
                    },
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }
        }

        AnimatedVisibility(visible = powerSaveOn) {
            PowerSaveGuardCard(
                shizukuReady = shizukuReadyNow,
                onClick = {
                    if (HeadUnitAutoStart.isShizukuReady()) {
                        scope.launch {
                            val disabled = withContext(Dispatchers.IO) {
                                dev.caraalink.service.PowerSaveGuard.disablePowerSaveNow(context)
                            }
                            powerSaveOn = dev.caraalink.service.PowerSaveGuard.isPowerSaveActive(context)
                            shizukuTick++
                            if (disabled) {
                                Toast.makeText(context, context.getString(R.string.power_save_paused_toast), Toast.LENGTH_SHORT).show()
                            } else {
                                dev.caraalink.service.PowerSaveGuard.openBatterySaverSettings(context)
                            }
                        }
                    } else {
                        dev.caraalink.service.PowerSaveGuard.openBatterySaverSettings(context)
                    }
                },
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }

        AnimatedVisibility(visible = !ignoringBattery) {
            BatteryGuardCard(
                onClick = { openBatteryOptimizationSettings(context) },
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }

        PreFlightChecklistCard(
            report = preFlightReport,
            onRefresh = { shizukuTick++ },
            onOpenRelay = onOpenRelay,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            initiallyExpanded = false,
        )

        val latestReport = driveHistory.firstOrNull()
        AnimatedVisibility(visible = latestReport != null && !carConnected) {
            latestReport?.let { rep ->
                DriveHealthBadgeCard(
                    report = rep,
                    onClick = { showHealthDialog = true },
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }
        }
        if (showHealthDialog && driveHistory.isNotEmpty()) {
            DriveHealthReportDialog(
                history = driveHistory,
                onDismiss = { showHealthDialog = false },
                onClearHistory = { dev.caraalink.diagnostics.DriveHealthStore.clearHistory(context) },
            )
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(12.dp))
            val car = painterResource(R.drawable.ic_car)
            val warning = rememberVectorPainter(Icons.Rounded.Warning)
            val pocketHostActive = deviceRole == AppSettings.DeviceRole.POCKET_PHONE &&
                (relayState.hostRunning || relayState.autoPilotActive) &&
                state == HomeState.READY
            when {
                pocketHostActive && relayState.clientConnected -> StatusRing(RingMode.FULL, car, stringResource(R.string.ring_connected))
                pocketHostActive -> StatusRing(RingMode.SPIN, car, stringResource(R.string.ring_searching))
                state == HomeState.READY -> StatusRing(RingMode.IDLE, car, stringResource(R.string.ring_ready))
                state == HomeState.SEARCHING -> StatusRing(RingMode.SPIN, car, stringResource(R.string.ring_searching))
                state == HomeState.CONNECTING -> StatusRing(RingMode.SPIN, car, stringResource(R.string.ring_connecting))
                state == HomeState.CONNECTED -> StatusRing(RingMode.FULL, car, stringResource(R.string.ring_connected))
                state == HomeState.NEEDS_TAP -> StatusRing(RingMode.ALERT, painterResource(R.drawable.ic_touch_app), stringResource(R.string.ring_needs_tap))
                state == HomeState.NOT_FOUND -> StatusRing(RingMode.ALERT, warning, stringResource(R.string.ring_not_found))
                state == HomeState.WIFI_OFF -> StatusRing(RingMode.ALERT, warning, stringResource(R.string.ring_wifi_off))
            }
            Spacer(Modifier.height(16.dp))
            val pin = AppSettings.relayPin(context)
            val title = when {
                pocketHostActive && relayState.clientConnected -> stringResource(R.string.home_pocket_connected_title)
                pocketHostActive -> stringResource(R.string.home_pocket_waiting_title, pin)
                state == HomeState.READY && deviceRole == AppSettings.DeviceRole.POCKET_PHONE -> stringResource(R.string.role_pocket_title)
                state == HomeState.READY && deviceRole == AppSettings.DeviceRole.CAR_DONGLE -> stringResource(R.string.role_dongle_title)
                state == HomeState.READY -> stringResource(R.string.home_ready_title)
                state == HomeState.NEEDS_TAP -> stringResource(R.string.home_needs_tap_title)
                state == HomeState.CONNECTED -> carName
                state == HomeState.SEARCHING -> if (isQdWifi) stringResource(R.string.home_qd_wifi_searching_title) else (searchName ?: stringResource(R.string.nearby_your_car))
                state == HomeState.CONNECTING -> searchName ?: stringResource(R.string.home_connecting_title)
                state == HomeState.NOT_FOUND -> if (connection.wireless == WirelessPhase.FAILED) {
                    stringResource(R.string.home_failed_title, searchName ?: "")
                } else {
                    stringResource(R.string.home_not_found_title)
                }
                state == HomeState.WIFI_OFF -> stringResource(R.string.home_wifi_off_title)
                else -> stringResource(R.string.home_ready_title)
            }
            val body = when {
                pocketHostActive && relayState.clientConnected -> stringResource(R.string.relay_status_connected, relayState.connectedPeer ?: "")
                pocketHostActive -> relayState.autoPilotStatus ?: stringResource(R.string.home_pocket_waiting_body)
                state == HomeState.READY && deviceRole == AppSettings.DeviceRole.POCKET_PHONE -> stringResource(R.string.home_pocket_idle_body, pin)
                state == HomeState.READY && deviceRole == AppSettings.DeviceRole.CAR_DONGLE ->
                    relayState.autoPilotStatus ?: stringResource(R.string.home_dongle_idle_body, pin)
                state == HomeState.READY -> stringResource(R.string.home_ready_body)
                state == HomeState.NEEDS_TAP -> stringResource(R.string.home_needs_tap_body)
                state == HomeState.CONNECTED -> stringResource(R.string.home_connected_body)
                state == HomeState.SEARCHING -> stringResource(if (isQdWifi) R.string.home_qd_wifi_searching_body else R.string.home_searching_body)
                state == HomeState.CONNECTING -> stringResource(R.string.home_connecting_body)
                state == HomeState.NOT_FOUND -> stringResource(R.string.home_not_found_body)
                state == HomeState.WIFI_OFF -> stringResource(R.string.home_wifi_off_body)
                else -> stringResource(R.string.home_ready_body)
            }
            AnimatedContent(
                targetState = title to body,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "homeText",
            ) { (t, b) ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (state == HomeState.CONNECTED) {
                        CarNameHeader(name = t, onRename = { showRenameCarDialog(context, connection) })
                    } else {
                        Text(t, style = MaterialTheme.typography.headlineMedium, color = Dash.Text, textAlign = TextAlign.Center)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(b, style = MaterialTheme.typography.bodyLarge, color = Dash.Muted, textAlign = TextAlign.Center)
                    if (connection.phase == ConnectionPhase.ERROR) {
                        connection.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                            Spacer(Modifier.height(6.dp))
                            Text(
                                err,
                                style = MaterialTheme.typography.bodySmall,
                                color = Dash.Amber,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
            AnimatedVisibility(visible = showStats && liveStats.isNotBlank()) {
                val linkTag = if (connection.link == CarLink.CABLE) {
                    stringResource(R.string.link_cable_short)
                } else {
                    connection.wirelessProtocol ?: stringResource(R.string.link_wireless_short)
                }
                LiveStatsPill(linkTag = linkTag, stats = liveStats, modifier = Modifier.padding(top = 10.dp))
            }
            if (state == HomeState.NEEDS_TAP && !shizukuReadyNow) {
                Spacer(Modifier.height(14.dp))
                MenuHint(stringResource(R.string.menu_start_server))
            }
            if (state == HomeState.NOT_FOUND) {
                connection.suggestion?.let { found ->
                    Spacer(Modifier.height(14.dp))
                    SuggestionTile(found.name) { startWireless(context, found.address, found.name) }
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(36.dp, Alignment.CenterHorizontally)) {
                Telltale(painterResource(R.drawable.ic_server), stringResource(R.string.tile_server), if (effectiveServerRunning) Lamp.ON else Lamp.ALERT)
                val cable = carConnected && connection.link == CarLink.CABLE
                Telltale(
                    painterResource(if (cable) R.drawable.ic_usb else R.drawable.ic_wifi),
                    stringResource(
                        when {
                            !carConnected -> R.string.tile_link
                            cable -> R.string.link_cable_short
                            else -> R.string.link_wireless_short
                        },
                    ),
                    when {
                        carConnected -> Lamp.ON
                        state == HomeState.WIFI_OFF -> Lamp.ALERT
                        else -> Lamp.OFF
                    },
                )
                Telltale(painterResource(R.drawable.ic_car), stringResource(R.string.tile_car), if (carConnected) Lamp.ON else Lamp.OFF)
            }
            Spacer(Modifier.height(12.dp))
            HomeActions(state, connection, deviceRole, relayState, onOpenNearby, onOpenRelay)
        }
        DashBottomBar(
            onOpenWireless = onOpenRelay,
            onOpenSettings = onOpenSettings,
            onShareLogs = {
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { DiagnosticLogger(context, "app").shareAllLogsIntent() } }
                        .onSuccess { context.startActivity(Intent.createChooser(it, null)) }
                        .onFailure { Toast.makeText(context, it.toString(), Toast.LENGTH_LONG).show() }
                }
            },
        )
    }
}

@Composable
private fun BetterAutoActiveCard(
    onPreview: () -> Unit,
    onConfigure: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, Dash.Emerald.copy(alpha = 0.45f), shape)
            .clickable(onClick = onConfigure)
            .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(Dash.Emerald))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.ba_mode_cockpit_title),
                color = Dash.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(stringResource(R.string.ba_home_card_ready), color = Dash.Muted, fontSize = 11.sp)
        }
        Spacer(Modifier.width(8.dp))
        val pillShape = RoundedCornerShape(12.dp)
        Box(
            Modifier
                .clip(pillShape)
                .background(Dash.Emerald.copy(alpha = 0.18f))
                .border(1.dp, Dash.Emerald.copy(alpha = 0.55f), pillShape)
                .clickable(onClick = onPreview)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(stringResource(R.string.ba_preview_btn), color = Dash.Emerald, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}

@Composable
private fun HeadUnitServerCard(
    running: Boolean,
    busy: Boolean,
    shizukuReady: Boolean,
    shizukuStatus: HeadUnitAutoStart.Status,
    onToggle: () -> Unit,
    onCardClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dotColor = if (running) Dash.Emerald else Dash.Amber
    val shape = RoundedCornerShape(16.dp)
    val subText = when {
        busy -> stringResource(R.string.home_server_working)
        !shizukuReady && shizukuStatus == HeadUnitAutoStart.Status.NEEDS_PERMISSION -> stringResource(R.string.home_shizuku_grant)
        !shizukuReady -> stringResource(R.string.home_shizuku_not_running)
        running && shizukuStatus == HeadUnitAutoStart.Status.READY -> stringResource(R.string.home_shizuku_ready)
        running -> stringResource(R.string.state_running)
        else -> stringResource(R.string.state_off)
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, if (running) Dash.Emerald.copy(alpha = 0.45f) else Dash.TileBorder, shape)
            .clickable(onClick = onCardClick)
            .padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.home_server_card_title),
                color = Dash.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(subText, color = Dash.Muted, fontSize = 11.sp)
        }
        Spacer(Modifier.width(8.dp))
        val pillShape = RoundedCornerShape(12.dp)
        val pillBg = when {
            !shizukuReady -> Dash.Amber.copy(alpha = 0.16f)
            running -> Dash.Teal.copy(alpha = 0.18f)
            else -> Dash.Emerald.copy(alpha = 0.18f)
        }
        val pillFg: Color = when {
            !shizukuReady -> Dash.Amber
            running -> Dash.Teal
            else -> Dash.Emerald
        }
        Box(
            Modifier
                .clip(pillShape)
                .background(pillBg)
                .border(1.dp, pillFg.copy(alpha = 0.55f), pillShape)
                .clickable(enabled = !busy, onClick = onToggle)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = pillFg)
            } else {
                Text(
                    when {
                        !shizukuReady -> stringResource(R.string.home_server_btn_open)
                        running -> stringResource(R.string.home_server_btn_stop)
                        else -> stringResource(R.string.home_server_btn_start)
                    },
                    color = pillFg,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
            }
        }
    }
}

private fun showRenameCarDialog(context: Context, connection: ConnectionSnapshot) {
    val carId = connection.carId ?: connection.target?.address ?: "default_car"
    val currentName = connection.carName.orEmpty()
    val input = EditText(context).apply {
        setText(currentName)
        hint = context.getString(R.string.home_rename_car_hint)
    }
    AlertDialog.Builder(context)
        .setTitle(R.string.home_rename_car_title)
        .setView(input)
        .setPositiveButton(R.string.save) { _, _ ->
            val v = input.text.toString().trim()
            CarProfiles.setCarAlias(context, carId, v)
            ConnectionStateHolder.update { it.copy(carName = v.ifEmpty { it.carModel ?: it.carName }) }
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}

@Composable
private fun CarNameHeader(name: String, onRename: () -> Unit) {
    Row(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onRename)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(name, style = MaterialTheme.typography.headlineMedium, color = Dash.Text, textAlign = TextAlign.Center)
        Spacer(Modifier.width(8.dp))
        Icon(rememberVectorPainter(Icons.Rounded.Edit), contentDescription = stringResource(R.string.home_tap_to_rename), tint = Dash.Teal, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun LiveStatsPill(linkTag: String, stats: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, Dash.Teal.copy(alpha = 0.4f), shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(linkTag, color = Dash.Teal, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.width(8.dp))
        Text(stats, color = Dash.Muted, fontSize = 11.sp)
    }
}

@Composable
private fun BatteryGuardCard(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, Dash.Amber.copy(alpha = 0.55f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(rememberVectorPainter(Icons.Rounded.Warning), contentDescription = null, tint = Dash.Amber, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.home_battery_title), color = Dash.Text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.home_battery_body), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.home_battery_fix), color = Dash.Amber, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun PowerSaveGuardCard(shizukuReady: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Dash.Teal.copy(alpha = 0.14f))
            .border(1.dp, Dash.Teal.copy(alpha = 0.55f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Warning, contentDescription = null, tint = Dash.Teal, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.home_power_save_title), color = Dash.Text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
            Text(
                stringResource(if (shizukuReady) R.string.home_power_save_body_shizuku else R.string.home_power_save_body),
                color = Dash.Muted,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.home_power_save_fix), color = Dash.Teal, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.ExtraBold)
    }
}

/** The main and secondary actions; each state offers its own next step. */
@Composable
private fun HomeActions(
    state: HomeState,
    connection: ConnectionSnapshot,
    deviceRole: AppSettings.DeviceRole,
    relayState: dev.caraalink.relay.RelayUiState,
    onOpenNearby: () -> Unit,
    onOpenRelay: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isQdWifi = connection.wirelessProtocol?.startsWith("QDLink") == true
    val showForceReset = connection.phase == ConnectionPhase.ERROR ||
        connection.phase == ConnectionPhase.RECONNECTING ||
        (connection.phase.isCarConnected() && connection.link == CarLink.CABLE)

    when (state) {
        HomeState.READY -> when (deviceRole) {
            AppSettings.DeviceRole.POCKET_PHONE -> {
                if (relayState.hostRunning || relayState.autoPilotActive) {
                    AmberButton(stringResource(R.string.relay_stop_host), { stopPocketRelayService(context) })
                    Spacer(Modifier.height(4.dp))
                    DashLink(stringResource(R.string.home_open_hotspot)) { openHotspotSettings(context) }
                } else {
                    GlowButton(stringResource(R.string.relay_start_host), { startPocketRelayService(context) })
                    Spacer(Modifier.height(4.dp))
                    DashLink(stringResource(R.string.home_open_relay_setup), onOpenRelay)
                }
            }
            AppSettings.DeviceRole.CAR_DONGLE -> {
                GlowButton(stringResource(R.string.home_connect_usb), {
                    val found = dev.caraalink.MainActivity.probeAttachedUsbAccessory(context, acceptAny = true)
                    if (!found) {
                        scope.launch {
                            val rec = withContext(Dispatchers.IO) {
                                dev.caraalink.service.PowerSaveGuard.recoverStuckUsbPort(context)
                            }
                            Toast.makeText(context, rec.detail, Toast.LENGTH_LONG).show()
                        }
                    }
                })
                Spacer(Modifier.height(4.dp))
                DashLink(stringResource(R.string.home_open_relay_setup), onOpenRelay)
            }
            AppSettings.DeviceRole.NORMAL -> {
                GlowButton(stringResource(R.string.home_connect_usb), {
                    val found = dev.caraalink.MainActivity.probeAttachedUsbAccessory(context, acceptAny = true)
                    if (!found) {
                        scope.launch {
                            val rec = withContext(Dispatchers.IO) {
                                dev.caraalink.service.PowerSaveGuard.recoverStuckUsbPort(context)
                            }
                            Toast.makeText(context, rec.detail, Toast.LENGTH_LONG).show()
                        }
                    }
                })
                Spacer(Modifier.height(4.dp))
                DashLink(stringResource(R.string.home_open_relay_setup), onOpenRelay)
            }
        }
        HomeState.SEARCHING, HomeState.CONNECTING -> {
            if (isQdWifi) {
                GlowButton(stringResource(R.string.home_open_hotspot), { openHotspotSettings(context) })
                Spacer(Modifier.height(4.dp))
                DashLink(stringResource(R.string.home_stop_wireless)) { stopLink(context) }
            } else {
                DashLink(stringResource(R.string.home_stop_wireless)) { stopLink(context) }
                DashLink(stringResource(R.string.home_use_another_car), onOpenNearby)
            }
        }
        HomeState.CONNECTED -> {
            if (connection.link == CarLink.WIRELESS) {
                DashLink(stringResource(R.string.home_disconnect)) { stopLink(context) }
            }
        }
        HomeState.NEEDS_TAP -> AmberButton(stringResource(R.string.open_aa), { AndroidAutoServer.openSettings(context) })
        HomeState.NOT_FOUND -> {
            GlowButton(stringResource(R.string.home_try_again), { retryWireless(context, connection) })
            Spacer(Modifier.height(4.dp))
            DashLink(stringResource(R.string.home_choose_car), onOpenNearby)
        }
        HomeState.WIFI_OFF -> {
            AmberButton(stringResource(R.string.home_wifi_settings), { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) })
            Spacer(Modifier.height(4.dp))
            DashLink(stringResource(R.string.home_try_again)) { retryWireless(context, connection) }
        }
    }
    if (showForceReset) {
        Spacer(Modifier.height(4.dp))
        Row(
            Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable {
                    forceResetCarLink(context)
                    Toast.makeText(context, context.getString(R.string.home_force_reset_done), Toast.LENGTH_SHORT).show()
                }
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, tint = Dash.Amber, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.home_force_reset_link), color = Dash.Amber, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Zips the logs and opens the share sheet. */
@Composable
fun SendLogsLink() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Spacer(Modifier.height(4.dp))
    DashLink(stringResource(R.string.home_send_logs)) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { DiagnosticLogger(context, "app").shareAllLogsIntent() } }
                .onSuccess { context.startActivity(Intent.createChooser(it, null)) }
                .onFailure { Toast.makeText(context, it.toString(), Toast.LENGTH_LONG).show() }
        }
    }
}

@Composable
private fun SuggestionTile(name: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Dash.Tile)
            .border(1.dp, Dash.Teal.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_car), contentDescription = null, tint = Dash.Teal)
        Spacer(Modifier.width(12.dp))
        Text(stringResource(R.string.home_found_nearby, name), color = Dash.Text, style = MaterialTheme.typography.bodyLarge)
    }
}
