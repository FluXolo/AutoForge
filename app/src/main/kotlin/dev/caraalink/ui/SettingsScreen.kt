package dev.caraalink.ui

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.caraalink.R
import dev.caraalink.aa.AaReconnectBus
import dev.caraalink.aa.AaSessionProbe
import dev.caraalink.aa.DayNightController
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.aa.NightMode
import dev.caraalink.audio.ShizukuAudioRouter
import dev.caraalink.obd.ObdManager
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.CarProfiles
import dev.caraalink.ui.theme.Dash
import dev.caraalink.update.UpdateChecker
import rikka.shizuku.Shizuku

/** Shared sub-page chrome with back arrow and forged-crimson header. */
@Composable
fun SubScreen(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxSize().dashGlow(Dash.GlowIdle), color = Color.Transparent, contentColor = Dash.Text) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, tint = Dash.Teal) }
                Spacer(Modifier.width(2.dp))
                Text(title.uppercase(), color = Dash.Teal, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.6.sp)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), content = content)
        }
    }
}

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onHelp: () -> Unit,
    onAbout: () -> Unit,
    onOpenRelay: () -> Unit,
    onOpenAdvanced: () -> Unit,
    onOpenBetterAuto: () -> Unit,
    onOpenObd: () -> Unit,
    onOpenProfiles: () -> Unit,
) {
    val context = LocalContext.current
    var autoSearchWireless by remember { mutableStateOf(AppSettings.autoSearchWireless(context)) }
    var btAuto by remember { mutableStateOf(AppSettings.btAutoConnectEnabled(context)) }
    var btName by remember { mutableStateOf(AppSettings.btAutoConnectName(context)) }
    var btPrewarm by remember { mutableStateOf(AppSettings.btPrewarmAa(context)) }
    var shizukuEnabled by remember { mutableStateOf(AppSettings.shizukuAutoStart(context)) }
    var shizukuSilentOnly by remember { mutableStateOf(AppSettings.shizukuSilentOnly(context)) }
    var shizukuDelaySec by remember { mutableIntStateOf(AppSettings.shizukuStopDelaySec(context)) }
    var projectionMode by remember { mutableStateOf(AppSettings.projectionMode(context)) }
    var audioRoute by remember { mutableStateOf(AppSettings.aaAudioRoute(context)) }
    var shizukuAudioRouter by remember { mutableStateOf(AppSettings.shizukuAudioRouter(context)) }
    var audioTarget by remember { mutableStateOf(AppSettings.shizukuAudioOutputTarget(context)) }
    var audioIncludeNav by remember { mutableStateOf(AppSettings.shizukuAudioIncludeNav(context)) }
    val audioRouterState by ShizukuAudioRouter.state.collectAsState()
    val obdState by ObdManager.snapshot.collectAsState()
    var bypassDriving by remember { mutableStateOf(AppSettings.bypassDrivingLock(context)) }
    var autoPausePowerSave by remember { mutableStateOf(AppSettings.autoPausePowerSave(context)) }
    var nightModePref by remember { mutableStateOf(AppSettings.nightModePref(context)) }
    var deviceRole by remember { mutableStateOf(AppSettings.deviceRole(context)) }
    var liveStats by remember { mutableStateOf(AppSettings.showHomeLiveStats(context)) }
    var autoMinimize by remember { mutableStateOf(AppSettings.autoMinimizeOnStream(context)) }
    var startupMsg by remember { mutableStateOf(AppSettings.carStartupMessage(context)) }
    var ignoringBattery by remember { mutableStateOf(true) }
    var statusTick by remember { mutableIntStateOf(0) }

    val showBtPicker = {
        pickBluetoothDevice(context) { name, addr ->
            AppSettings.setBtAutoConnectDevice(context, name, addr)
            AppSettings.setBtAutoConnectEnabled(context, true)
            btAuto = true
            btName = name
        }
    }
    val btPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            showBtPicker()
        } else {
            AppSettings.setBtAutoConnectEnabled(context, false)
            btAuto = false
            Toast.makeText(context, context.getString(R.string.settings_bt_need_perm), Toast.LENGTH_LONG).show()
        }
    }
    val startBtFlow = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            showBtPicker()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                statusTick++
                deviceRole = AppSettings.deviceRole(context)
                autoSearchWireless = AppSettings.autoSearchWireless(context)
                btPrewarm = AppSettings.btPrewarmAa(context)
                shizukuSilentOnly = AppSettings.shizukuSilentOnly(context)
                shizukuDelaySec = AppSettings.shizukuStopDelaySec(context)
                projectionMode = AppSettings.projectionMode(context)
                audioRoute = AppSettings.aaAudioRoute(context)
                shizukuAudioRouter = AppSettings.shizukuAudioRouter(context)
                audioTarget = AppSettings.shizukuAudioOutputTarget(context)
                audioIncludeNav = AppSettings.shizukuAudioIncludeNav(context)
                nightModePref = AppSettings.nightModePref(context)
                btAuto = AppSettings.btAutoConnectEnabled(context)
                btName = AppSettings.btAutoConnectName(context)
                autoPausePowerSave = AppSettings.autoPausePowerSave(context)
                val pm = context.getSystemService(PowerManager::class.java)
                ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        val listener = Shizuku.OnRequestPermissionResultListener { _, _ -> statusTick++ }
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
        }
    }

    val shizukuStatus = remember(shizukuEnabled, statusTick) { HeadUnitAutoStart.status(context) }
    val shizukuSummary = when (shizukuStatus) {
        HeadUnitAutoStart.Status.OFF -> stringResource(R.string.settings_shizuku_off)
        HeadUnitAutoStart.Status.READY -> stringResource(R.string.settings_shizuku_ready)
        HeadUnitAutoStart.Status.NEEDS_PERMISSION -> stringResource(R.string.settings_shizuku_needs_perm)
        HeadUnitAutoStart.Status.SHIZUKU_NOT_RUNNING -> stringResource(R.string.settings_shizuku_not_running)
        HeadUnitAutoStart.Status.SHIZUKU_TOO_OLD -> stringResource(R.string.settings_shizuku_too_old)
        HeadUnitAutoStart.Status.NO_ANDROID_AUTO -> stringResource(R.string.settings_shizuku_no_aa)
    }

    val nightModeLabel = when (nightModePref) {
        AppSettings.NightModePref.AUTO_SOLAR_AMBIENT -> stringResource(R.string.night_mode_solar_ambient)
        AppSettings.NightModePref.AUTO_SOLAR -> stringResource(R.string.night_mode_auto)
        AppSettings.NightModePref.FOLLOW_PHONE -> stringResource(R.string.night_mode_phone)
        AppSettings.NightModePref.ALWAYS_DARK -> stringResource(R.string.night_mode_dark)
        AppSettings.NightModePref.ALWAYS_LIGHT -> stringResource(R.string.night_mode_light)
    }
    val audioRouteLabel = when (audioRoute) {
        AppSettings.AaAudioRoute.LOSSLESS_PCM -> stringResource(R.string.audio_route_lossless_pcm)
        AppSettings.AaAudioRoute.BT_PREFERRED -> stringResource(R.string.audio_route_bt)
        AppSettings.AaAudioRoute.DEVICE_ONLY -> stringResource(R.string.audio_route_device)
        AppSettings.AaAudioRoute.PHONE_DIRECT -> stringResource(R.string.audio_route_phone_direct)
    }
    val audioTargetLabel = when (audioTarget) {
        ShizukuAudioRouter.OutputTarget.AUTO_CAR -> stringResource(R.string.audio_target_auto)
        ShizukuAudioRouter.OutputTarget.USB_OR_AUX -> stringResource(R.string.audio_target_usb)
        ShizukuAudioRouter.OutputTarget.BLUETOOTH_A2DP -> stringResource(R.string.audio_target_bt)
        ShizukuAudioRouter.OutputTarget.SYSTEM_DEFAULT -> stringResource(R.string.audio_target_system)
    }
    val profileCount = remember(statusTick) { CarProfiles.listProfiles(context).size }
    val roleLabel = when (deviceRole) {
        AppSettings.DeviceRole.NORMAL -> stringResource(R.string.role_normal_title)
        AppSettings.DeviceRole.POCKET_PHONE -> stringResource(R.string.role_pocket_title)
        AppSettings.DeviceRole.CAR_DONGLE -> stringResource(R.string.role_dongle_title)
    }
    val shizukuDelayLabel = when (shizukuDelaySec) {
        5 -> stringResource(R.string.shizuku_delay_5s)
        60 -> stringResource(R.string.shizuku_delay_1m)
        300 -> stringResource(R.string.shizuku_delay_5m)
        -1 -> stringResource(R.string.shizuku_delay_never)
        else -> stringResource(R.string.shizuku_delay_3m)
    }
    val projectionModeLabel = when (projectionMode) {
        AppSettings.ProjectionMode.ANDROID_AUTO -> stringResource(R.string.ba_mode_aa_title)
        AppSettings.ProjectionMode.BETTERAUTO_COCKPIT -> stringResource(R.string.ba_mode_cockpit_title)
        AppSettings.ProjectionMode.BETTERAUTO_APP -> stringResource(R.string.ba_mode_app_title)
    }

    SubScreen(stringResource(R.string.settings), onBack) {
        // 1. Connection & Wireless
        SettingsSectionHeader(stringResource(R.string.settings_cat_connection))
        WirelessCarRow()
        DashGroup {
            SettingsRow(
                icon = painterResource(R.drawable.ic_wifi),
                label = stringResource(R.string.settings_relay_title),
                supporting = roleLabel,
                onClick = onOpenRelay,
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_wifi),
                label = stringResource(R.string.settings_auto_search_wireless_title),
                supporting = stringResource(R.string.settings_auto_search_wireless_summary),
                checked = autoSearchWireless,
                onCheckedChange = { on ->
                    AppSettings.setAutoSearchWireless(context, on)
                    autoSearchWireless = on
                },
                onRowClick = {
                    val next = !autoSearchWireless
                    AppSettings.setAutoSearchWireless(context, next)
                    autoSearchWireless = next
                },
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_devices),
                label = stringResource(R.string.settings_bt_auto_title),
                supporting = if (btAuto && !btName.isNullOrBlank()) {
                    stringResource(R.string.settings_bt_auto_device, btName!!)
                } else {
                    stringResource(R.string.settings_bt_auto_off)
                },
                checked = btAuto,
                onCheckedChange = { on ->
                    if (on) {
                        startBtFlow()
                    } else {
                        AppSettings.setBtAutoConnectEnabled(context, false)
                        btAuto = false
                    }
                },
                onRowClick = { startBtFlow() },
            )
        }

        // 2. Android Auto & Driving
        SettingsSectionHeader(stringResource(R.string.settings_cat_aa))
        DashGroup {
            SettingsRow(
                icon = painterResource(R.drawable.ic_car),
                label = stringResource(R.string.ba_settings_row_title),
                supporting = projectionModeLabel,
                onClick = onOpenBetterAuto,
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_server),
                label = stringResource(R.string.settings_shizuku_title),
                supporting = shizukuSummary,
                checked = shizukuEnabled,
                onCheckedChange = { on ->
                    AppSettings.setShizukuAutoStart(context, on)
                    shizukuEnabled = on
                    if (on) HeadUnitAutoStart.requestPermission()
                    statusTick++
                },
                onRowClick = {
                    if (shizukuStatus == HeadUnitAutoStart.Status.NEEDS_PERMISSION) {
                        HeadUnitAutoStart.requestPermission()
                        statusTick++
                    } else {
                        val next = !shizukuEnabled
                        AppSettings.setShizukuAutoStart(context, next)
                        shizukuEnabled = next
                        if (next) HeadUnitAutoStart.requestPermission()
                        statusTick++
                    }
                },
            )
            if (shizukuEnabled) {
                SettingsSwitchRow(
                    icon = painterResource(R.drawable.ic_server),
                    label = stringResource(R.string.settings_shizuku_silent_only_title),
                    supporting = stringResource(R.string.settings_shizuku_silent_only_summary),
                    checked = shizukuSilentOnly,
                    onCheckedChange = { on ->
                        AppSettings.setShizukuSilentOnly(context, on)
                        shizukuSilentOnly = on
                    },
                    onRowClick = {
                        val next = !shizukuSilentOnly
                        AppSettings.setShizukuSilentOnly(context, next)
                        shizukuSilentOnly = next
                    },
                )
                SettingsSwitchRow(
                    icon = painterResource(R.drawable.ic_server),
                    label = stringResource(R.string.settings_bt_prewarm_title),
                    supporting = stringResource(R.string.settings_bt_prewarm_summary),
                    checked = btPrewarm,
                    onCheckedChange = { on ->
                        AppSettings.setBtPrewarmAa(context, on)
                        btPrewarm = on
                    },
                    onRowClick = {
                        val next = !btPrewarm
                        AppSettings.setBtPrewarmAa(context, next)
                        btPrewarm = next
                    },
                )
                SettingsRow(
                    icon = painterResource(R.drawable.ic_server),
                    label = stringResource(R.string.settings_shizuku_delay_title),
                    supporting = shizukuDelayLabel,
                ) {
                    val values = arrayOf(5, 60, 180, 300, -1)
                    val labels = arrayOf(
                        context.getString(R.string.shizuku_delay_5s),
                        context.getString(R.string.shizuku_delay_1m),
                        context.getString(R.string.shizuku_delay_3m),
                        context.getString(R.string.shizuku_delay_5m),
                        context.getString(R.string.shizuku_delay_never),
                    )
                    AlertDialog.Builder(context)
                        .setTitle(R.string.settings_shizuku_delay_title)
                        .setSingleChoiceItems(labels, values.indexOf(shizukuDelaySec).coerceAtLeast(0)) { d, which ->
                            val picked = values[which]
                            AppSettings.setShizukuStopDelaySec(context, picked)
                            shizukuDelaySec = picked
                            d.dismiss()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_car),
                label = stringResource(R.string.settings_driving_lock_title),
                supporting = stringResource(R.string.settings_driving_lock_summary),
                checked = bypassDriving,
                onCheckedChange = { on ->
                    AppSettings.setBypassDrivingLock(context, on)
                    bypassDriving = on
                },
                onRowClick = {
                    val next = !bypassDriving
                    AppSettings.setBypassDrivingLock(context, next)
                    bypassDriving = next
                },
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_usb),
                label = stringResource(R.string.settings_auto_pause_ps_title),
                supporting = stringResource(R.string.settings_auto_pause_ps_summary),
                checked = autoPausePowerSave,
                onCheckedChange = { on ->
                    AppSettings.setAutoPausePowerSave(context, on)
                    autoPausePowerSave = on
                },
                onRowClick = {
                    val next = !autoPausePowerSave
                    AppSettings.setAutoPausePowerSave(context, next)
                    autoPausePowerSave = next
                },
            )
            SettingsRow(
                icon = painterResource(R.drawable.ic_tune),
                label = stringResource(R.string.settings_night_mode_title),
                supporting = nightModeLabel,
            ) {
                val modes = AppSettings.NightModePref.entries
                val labels = arrayOf(
                    context.getString(R.string.night_mode_solar_ambient),
                    context.getString(R.string.night_mode_auto),
                    context.getString(R.string.night_mode_phone),
                    context.getString(R.string.night_mode_dark),
                    context.getString(R.string.night_mode_light),
                )
                AlertDialog.Builder(context)
                    .setTitle(R.string.settings_night_mode_title)
                    .setSingleChoiceItems(labels, modes.indexOf(nightModePref).coerceAtLeast(0)) { d, which ->
                        val picked = modes[which]
                        AppSettings.setNightModePref(context, picked)
                        nightModePref = picked
                        DayNightController.evaluateNow(context, fromLuxSensor = false)
                        NightMode.current(context)?.let { AaSessionProbe.active?.pushNightMode(it) }
                        d.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            SettingsRow(
                icon = painterResource(R.drawable.ic_car),
                label = stringResource(R.string.profiles_settings_row_title),
                supporting = stringResource(R.string.profiles_settings_row_summary, profileCount, nightModeLabel),
                onClick = onOpenProfiles,
            )
            SettingsRow(
                icon = painterResource(R.drawable.ic_devices),
                label = stringResource(R.string.obd_settings_row_title),
                supporting = if (obdState.isLive) {
                    obdState.compactHudText(AppSettings.betterAutoUseMph(context))
                        .ifBlank { obdState.deviceName }
                } else {
                    AppSettings.obdDeviceName(context) ?: stringResource(R.string.obd_settings_row_summary)
                },
                onClick = onOpenObd,
            )
        }

        // 2b. Audio & Lossless Shizuku Router
        SettingsSectionHeader(stringResource(R.string.settings_cat_audio))
        DashGroup {
            SettingsRow(
                icon = painterResource(R.drawable.ic_tune),
                label = stringResource(R.string.audio_route_title),
                supporting = audioRouteLabel,
            ) {
                val routes = listOf(
                    AppSettings.AaAudioRoute.PHONE_DIRECT,
                    AppSettings.AaAudioRoute.LOSSLESS_PCM,
                    AppSettings.AaAudioRoute.BT_PREFERRED,
                    AppSettings.AaAudioRoute.DEVICE_ONLY,
                )
                val labels = arrayOf(
                    context.getString(R.string.audio_route_phone_direct),
                    context.getString(R.string.audio_route_lossless_pcm),
                    context.getString(R.string.audio_route_bt),
                    context.getString(R.string.audio_route_device),
                )
                AlertDialog.Builder(context)
                    .setTitle(R.string.audio_route_title)
                    .setSingleChoiceItems(labels, routes.indexOf(audioRoute).coerceAtLeast(0)) { d, which ->
                        val picked = routes[which]
                        AppSettings.setAaAudioRoute(context, picked)
                        audioRoute = picked
                        AaReconnectBus.onVideoSettingsChanged?.invoke()
                        d.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_server),
                label = stringResource(R.string.audio_router_title),
                supporting = if (audioRouterState.active) {
                    audioRouterState.statusText
                } else if (audioRouterState.lastError != null) {
                    audioRouterState.lastError
                } else {
                    stringResource(R.string.audio_router_summary)
                },
                checked = shizukuAudioRouter,
                onCheckedChange = { on ->
                    AppSettings.setShizukuAudioRouter(context, on)
                    shizukuAudioRouter = on
                    if (on) {
                        if (!HeadUnitAutoStart.isShizukuReady()) {
                            HeadUnitAutoStart.requestPermission()
                        } else if (dev.caraalink.connection.ConnectionStateHolder.snapshot.phase.isCarConnected()) {
                            ShizukuAudioRouter.start(context)
                        }
                    } else {
                        ShizukuAudioRouter.stop()
                    }
                },
                onRowClick = {
                    val next = !shizukuAudioRouter
                    AppSettings.setShizukuAudioRouter(context, next)
                    shizukuAudioRouter = next
                    if (next) {
                        if (!HeadUnitAutoStart.isShizukuReady()) {
                            HeadUnitAutoStart.requestPermission()
                        } else if (dev.caraalink.connection.ConnectionStateHolder.snapshot.phase.isCarConnected()) {
                            ShizukuAudioRouter.start(context)
                        }
                    } else {
                        ShizukuAudioRouter.stop()
                    }
                },
            )
            if (shizukuAudioRouter) {
                SettingsRow(
                    icon = painterResource(R.drawable.ic_devices),
                    label = stringResource(R.string.audio_target_title),
                    supporting = audioTargetLabel,
                ) {
                    val targets = ShizukuAudioRouter.OutputTarget.entries
                    val labels = arrayOf(
                        context.getString(R.string.audio_target_auto),
                        context.getString(R.string.audio_target_usb),
                        context.getString(R.string.audio_target_bt),
                        context.getString(R.string.audio_target_system),
                    )
                    AlertDialog.Builder(context)
                        .setTitle(R.string.audio_target_title)
                        .setSingleChoiceItems(labels, targets.indexOf(audioTarget).coerceAtLeast(0)) { d, which ->
                            val picked = targets[which]
                            AppSettings.setShizukuAudioOutputTarget(context, picked)
                            audioTarget = picked
                            if (ShizukuAudioRouter.isActive()) {
                                ShizukuAudioRouter.stop()
                                ShizukuAudioRouter.start(context)
                            }
                            d.dismiss()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
                SettingsSwitchRow(
                    icon = painterResource(R.drawable.ic_car),
                    label = stringResource(R.string.audio_include_nav_title),
                    supporting = stringResource(R.string.audio_include_nav_summary),
                    checked = audioIncludeNav,
                    onCheckedChange = { on ->
                        AppSettings.setShizukuAudioIncludeNav(context, on)
                        audioIncludeNav = on
                    },
                    onRowClick = {
                        val next = !audioIncludeNav
                        AppSettings.setShizukuAudioIncludeNav(context, next)
                        audioIncludeNav = next
                    },
                )
            }
        }

        // 3. Display & Convenience
        SettingsSectionHeader(stringResource(R.string.settings_cat_display))
        DashGroup {
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_devices),
                label = stringResource(R.string.settings_auto_minimize),
                supporting = stringResource(R.string.settings_auto_minimize_summary),
                checked = autoMinimize,
                onCheckedChange = { on ->
                    AppSettings.setAutoMinimizeOnStream(context, on)
                    autoMinimize = on
                },
                onRowClick = {
                    val next = !autoMinimize
                    AppSettings.setAutoMinimizeOnStream(context, next)
                    autoMinimize = next
                },
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_tune),
                label = stringResource(R.string.settings_live_stats_title),
                supporting = stringResource(R.string.settings_live_stats_summary),
                checked = liveStats,
                onCheckedChange = { on ->
                    AppSettings.setShowHomeLiveStats(context, on)
                    liveStats = on
                },
                onRowClick = {
                    val next = !liveStats
                    AppSettings.setShowHomeLiveStats(context, next)
                    liveStats = next
                },
            )
            SettingsRow(
                icon = rememberVectorPainter(Icons.Rounded.Edit),
                label = stringResource(R.string.settings_startup_message),
                supporting = startupMsg.trim().ifEmpty { stringResource(R.string.settings_startup_message_empty) },
            ) {
                val input = EditText(context).apply {
                    setText(startupMsg)
                    hint = context.getString(R.string.settings_startup_message_hint)
                }
                AlertDialog.Builder(context)
                    .setTitle(R.string.settings_startup_message)
                    .setView(input)
                    .setPositiveButton(R.string.save) { _, _ ->
                        val v = input.text.toString().trim()
                        AppSettings.setCarStartupMessage(context, v)
                        startupMsg = v
                    }
                    .setNeutralButton(R.string.clear) { _, _ ->
                        AppSettings.setCarStartupMessage(context, "")
                        startupMsg = ""
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            SettingsRow(
                icon = painterResource(R.drawable.ic_server),
                label = stringResource(R.string.settings_battery_title),
                supporting = if (ignoringBattery) {
                    stringResource(R.string.settings_battery_ok)
                } else {
                    stringResource(R.string.settings_battery_restricted)
                },
            ) {
                openBatteryOptimizationSettings(context)
            }
        }

        // 4. Advanced (Power Users)
        SettingsSectionHeader(stringResource(R.string.settings_cat_advanced))
        DashGroup {
            SettingsRow(
                painterResource(R.drawable.ic_tune),
                stringResource(R.string.settings_advanced),
                supporting = stringResource(R.string.settings_advanced_summary),
            ) {
                AlertDialog.Builder(context)
                    .setTitle(R.string.adv_warning_title)
                    .setMessage(R.string.adv_warning_body)
                    .setPositiveButton(R.string.adv_warning_continue) { _, _ -> onOpenAdvanced() }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }

        // 5. App & Support
        SettingsSectionHeader(stringResource(R.string.settings_cat_app))
        DashGroup {
            SettingsRow(rememberVectorPainter(Icons.Rounded.Refresh), stringResource(R.string.settings_updates)) {
                UpdateChecker.checkNow(context, manual = true)
            }
            SettingsRow(painterResource(R.drawable.ic_help), stringResource(R.string.help), onClick = onHelp)
            SettingsRow(rememberVectorPainter(Icons.Rounded.Info), stringResource(R.string.settings_about), onClick = onAbout)
        }
        Spacer(Modifier.height(6.dp))
        Byline(Modifier.padding(horizontal = 24.dp, vertical = 14.dp))
    }
}

internal fun pickBluetoothDevice(
    context: Context,
    titleRes: Int = R.string.settings_bt_auto_pick,
    onPicked: (name: String, address: String) -> Unit,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    val bm = context.getSystemService(BluetoothManager::class.java)
    val paired = runCatching {
        bm?.adapter?.bondedDevices
            ?.mapNotNull { dev ->
                val addr = runCatching { dev.address }.getOrNull() ?: return@mapNotNull null
                val name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: addr
                name to addr
            }
            ?.sortedBy { it.first.lowercase() }
            .orEmpty()
    }.getOrDefault(emptyList())

    if (paired.isEmpty()) {
        Toast.makeText(context, context.getString(R.string.settings_bt_no_paired), Toast.LENGTH_LONG).show()
        return
    }
    val labels = paired.map { "${it.first} (${it.second})" }.toTypedArray()
    AlertDialog.Builder(context)
        .setTitle(titleRes)
        .setItems(labels) { _, idx ->
            val (name, addr) = paired[idx]
            onPicked(name, addr)
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}

@Composable
private fun WirelessCarRow() {
    val context = LocalContext.current
    var car by remember { mutableStateOf(AppSettings.wirelessCar(context)) }
    val name = car?.name ?: return
    DashGroup {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(stringResource(R.string.settings_wireless_car), style = MaterialTheme.typography.bodyLarge) },
            supportingContent = { Text(name) },
            leadingContent = { Icon(painterResource(R.drawable.ic_car), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            trailingContent = {
                TextButton(onClick = {
                    AppSettings.setWirelessCar(context, null)
                    car = null
                }) { Text(stringResource(R.string.settings_forget), fontWeight = FontWeight.Bold) }
            },
        )
    }
}

@Composable
internal fun DashGroup(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, Dash.TileBorder, shape),
        content = content,
    )
}

@Composable
internal fun SettingsRow(icon: Painter, label: String, supporting: String? = null, onClick: () -> Unit) {
    val side = if (LocalLayoutDirection.current == LayoutDirection.Ltr) TextAlign.Left else TextAlign.Right
    val own = TextStyle(textDirection = TextDirection.Content, textAlign = side)
    ListItem(
        headlineContent = { Text(label, style = MaterialTheme.typography.bodyLarge.merge(own)) },
        supportingContent = supporting?.let { { Text(it, color = Dash.Muted, style = LocalTextStyle.current.merge(own)) } },
        leadingContent = { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
internal fun SettingsSwitchRow(
    icon: Painter,
    label: String,
    supporting: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onRowClick: () -> Unit,
) {
    val side = if (LocalLayoutDirection.current == LayoutDirection.Ltr) TextAlign.Left else TextAlign.Right
    val own = TextStyle(textDirection = TextDirection.Content, textAlign = side)
    ListItem(
        headlineContent = { Text(label, style = MaterialTheme.typography.bodyLarge.merge(own)) },
        supportingContent = supporting?.let { { Text(it, color = Dash.Muted, style = LocalTextStyle.current.merge(own)) } },
        leadingContent = { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onCheckedChange) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onRowClick),
    )
}
