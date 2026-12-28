package dev.caraalink.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.diagnostics.PreFlightChecker
import dev.caraalink.relay.BleAutoPilot
import dev.caraalink.relay.RelayManager
import dev.caraalink.relay.RelayStateHolder
import dev.caraalink.relay.RelayUiState
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.theme.Dash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RelayScreen(onBack: () -> Unit, onOpenNearby: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var role by remember { mutableStateOf(AppSettings.deviceRole(context)) }
    var pin by remember { mutableStateOf(AppSettings.relayPin(context)) }
    var btEnabled by remember { mutableStateOf(AppSettings.btAutoConnectEnabled(context)) }
    var btName by remember { mutableStateOf(AppSettings.btAutoConnectName(context)) }
    var autoPilot by remember { mutableStateOf(AppSettings.autoPilotEnabled(context)) }
    var dongleZeroRecode by remember { mutableStateOf(AppSettings.dongleZeroRecode(context)) }
    var dongleNativeWaa by remember { mutableStateOf(AppSettings.dongleNativeWirelessAa(context)) }
    var bleBeacon by remember { mutableStateOf(AppSettings.autoPilotBleEnabled(context)) }
    var powerWake by remember { mutableStateOf(AppSettings.dongleAutoWakeOnPower(context)) }
    var pocketAlwaysReady by remember { mutableStateOf(AppSettings.pocketAlwaysReady(context)) }
    var unifiedStandby by remember { mutableStateOf(AppSettings.unifiedWirelessStandby(context)) }
    var wifiBand by remember { mutableStateOf(AppSettings.autoPilotWifiBand(context)) }
    var kioskDim by remember { mutableStateOf(AppSettings.dongleKioskDim(context)) }
    var pairedMainName by remember { mutableStateOf(AppSettings.donglePairedMainName(context)) }
    var probing by remember { mutableStateOf(false) }
    var probeStatus by remember { mutableStateOf<String?>(null) }
    var checkTick by remember { mutableIntStateOf(0) }

    var relayState by remember { mutableStateOf(RelayStateHolder.state) }
    DisposableEffect(Unit) {
        val listener: (RelayUiState) -> Unit = { relayState = it }
        RelayStateHolder.addListener(listener)
        onDispose { RelayStateHolder.removeListener(listener) }
    }

    val applySetAndForget: (AppSettings.DeviceRole) -> Unit = { targetRole ->
        AppSettings.setAutoPilotEnabled(context, true)
        AppSettings.setAutoPilotBleEnabled(context, true)
        AppSettings.setAutoPilotWifiBand(context, AppSettings.WifiBandPref.AUTO_5GHZ)
        autoPilot = true
        bleBeacon = true
        wifiBand = AppSettings.WifiBandPref.AUTO_5GHZ
        if (HeadUnitAutoStart.isShizukuReady()) {
            AppSettings.setShizukuAutoStart(context, true)
        }
        val pm = context.getSystemService(PowerManager::class.java)
        val unrestricted = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        if (!unrestricted) {
            openBatteryOptimizationSettings(context)
        }
        if (targetRole == AppSettings.DeviceRole.POCKET_PHONE) {
            AppSettings.setPocketAlwaysReady(context, true)
            AppSettings.setUnifiedWirelessStandby(context, true)
            pocketAlwaysReady = true
            unifiedStandby = true
            dev.caraalink.service.DonglePowerWakeJobService.sync(context)
            BleAutoPilot.armBackgroundBleScan(context)
            startPocketRelayService(context)
            Toast.makeText(context, context.getString(R.string.setforget_done_pocket), Toast.LENGTH_LONG).show()
        } else if (targetRole == AppSettings.DeviceRole.CAR_DONGLE) {
            AppSettings.setDongleAutoWakeOnPower(context, true)
            AppSettings.setDongleKioskDim(context, true)
            AppSettings.setDongleZeroRecode(context, true)
            AppSettings.setDongleNativeWirelessAa(context, true)
            powerWake = true
            kioskDim = true
            dongleZeroRecode = true
            dongleNativeWaa = true
            dev.caraalink.service.DonglePowerWakeJobService.sync(context)
            startDongleAutoPilotService(context)
            Toast.makeText(context, context.getString(R.string.setforget_done_dongle), Toast.LENGTH_LONG).show()
        }
        checkTick++
    }
    var pendingSetAndForgetRole by remember { mutableStateOf<AppSettings.DeviceRole?>(null) }
    val setAndForgetPerms = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val r = pendingSetAndForgetRole
        pendingSetAndForgetRole = null
        if (r != null) applySetAndForget(r)
        checkTick++
    }
    val launchSetAndForget: (AppSettings.DeviceRole) -> Unit = { targetRole ->
        val needed = PreFlightChecker.requiredWirelessPermissions(targetRole).filter { perm ->
            context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            pendingSetAndForgetRole = targetRole
            setAndForgetPerms.launch(needed.toTypedArray())
        } else {
            applySetAndForget(targetRole)
        }
    }

    val pickCarBt = {
        pickBluetoothDevice(context) { name, addr ->
            AppSettings.setBtAutoConnectDevice(context, name, addr)
            AppSettings.setBtAutoConnectEnabled(context, true)
            btEnabled = true
            btName = name
        }
    }
    val pickMainBt = {
        pickBluetoothDevice(context, titleRes = R.string.autopilot_pick_main_bt_title) { name, addr ->
            AppSettings.setDonglePairedMainDevice(context, name, addr)
            pairedMainName = name
        }
    }
    var pendingBtAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val btPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            pendingBtAction?.invoke()
        } else {
            Toast.makeText(context, context.getString(R.string.settings_bt_need_perm), Toast.LENGTH_LONG).show()
        }
        pendingBtAction = null
    }
    val runWithBtPerm: (() -> Unit) -> Unit = { action ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingBtAction = action
            btPerm.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            action()
        }
    }

    SubScreen(stringResource(R.string.relay_screen_title), onBack) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Text(
                stringResource(R.string.relay_role_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = Dash.Muted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            )

            RoleOptionCard(
                icon = painterResource(R.drawable.ic_usb),
                title = stringResource(R.string.role_normal_title),
                summary = stringResource(R.string.role_normal_summary),
                selected = role == AppSettings.DeviceRole.NORMAL,
            ) {
                if (relayState.hostRunning || relayState.autoPilotActive) stopPocketRelayService(context)
                AppSettings.setDeviceRole(context, AppSettings.DeviceRole.NORMAL)
                role = AppSettings.DeviceRole.NORMAL
                dev.caraalink.service.DonglePowerWakeJobService.sync(context)
                if (AppSettings.isMainPhoneWirelessReady(context)) {
                    BleAutoPilot.armBackgroundBleScan(context)
                } else {
                    BleAutoPilot.disarmBackgroundBleScan(context)
                }
                checkTick++
            }

            RoleOptionCard(
                icon = painterResource(R.drawable.ic_wifi),
                title = stringResource(R.string.role_pocket_title),
                summary = stringResource(R.string.role_pocket_summary),
                selected = role == AppSettings.DeviceRole.POCKET_PHONE,
            ) {
                AppSettings.setDeviceRole(context, AppSettings.DeviceRole.POCKET_PHONE)
                role = AppSettings.DeviceRole.POCKET_PHONE
                dev.caraalink.service.DonglePowerWakeJobService.sync(context)
                if (AppSettings.isMainPhoneWirelessReady(context)) {
                    BleAutoPilot.armBackgroundBleScan(context)
                }
                checkTick++
            }

            RoleOptionCard(
                icon = painterResource(R.drawable.ic_car),
                title = stringResource(R.string.role_dongle_title),
                summary = stringResource(R.string.role_dongle_summary),
                selected = role == AppSettings.DeviceRole.CAR_DONGLE,
            ) {
                if (relayState.hostRunning) stopPocketRelayService(context)
                BleAutoPilot.disarmBackgroundBleScan(context)
                AppSettings.setDeviceRole(context, AppSettings.DeviceRole.CAR_DONGLE)
                role = AppSettings.DeviceRole.CAR_DONGLE
                dev.caraalink.service.DonglePowerWakeJobService.sync(context)
                checkTick++
            }

            AnimatedVisibility(visible = role == AppSettings.DeviceRole.NORMAL) {
                RelayTileCard {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.hybrid_standby_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text(stringResource(R.string.hybrid_standby_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = unifiedStandby,
                            onCheckedChange = { on ->
                                AppSettings.setUnifiedWirelessStandby(context, on)
                                unifiedStandby = on
                                if (on) {
                                    AppSettings.setAutoPilotEnabled(context, true)
                                    AppSettings.setAutoPilotBleEnabled(context, true)
                                    BleAutoPilot.armBackgroundBleScan(context)
                                } else {
                                    BleAutoPilot.disarmBackgroundBleScan(context)
                                }
                                checkTick++
                            },
                        )
                    }
                }
            }

            if (role != AppSettings.DeviceRole.NORMAL) {
                Spacer(Modifier.height(6.dp))
                val preFlight = remember(checkTick, role, relayState, autoPilot, bleBeacon, powerWake, pocketAlwaysReady) {
                    PreFlightChecker.evaluate(context)
                }
                PreFlightChecklistCard(
                    report = preFlight,
                    onRefresh = { checkTick++ },
                    initiallyExpanded = !preFlight.allReady,
                )
            }

            AnimatedVisibility(visible = role == AppSettings.DeviceRole.POCKET_PHONE) {
                Column(Modifier.padding(top = 8.dp)) {
                    RelayTileCard {
                        Text(stringResource(R.string.setforget_title), color = Dash.Emerald, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(stringResource(R.string.setforget_pocket_body), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(12.dp))
                        GlowButton(stringResource(R.string.setforget_btn), { launchSetAndForget(AppSettings.DeviceRole.POCKET_PHONE) })
                    }

                    RelayTileCard {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.relay_pin_label), color = Dash.Muted, fontSize = 12.sp)
                                Text(pin, color = Dash.Teal, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 4.sp)
                            }
                            TextButton(onClick = {
                                val next = AppSettings.regenerateRelayPin(context)
                                pin = next
                                if (relayState.hostRunning) {
                                    stopPocketRelayService(context)
                                    startPocketRelayService(context)
                                } else if (pocketAlwaysReady) {
                                    BleAutoPilot.armBackgroundBleScan(context)
                                }
                            }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, tint = Dash.Teal, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.relay_pin_new), color = Dash.Teal, fontWeight = FontWeight.Bold)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        val statusText = when {
                            relayState.clientConnected -> stringResource(R.string.relay_status_connected, relayState.connectedPeer ?: "")
                            relayState.autoPilotActive -> relayState.autoPilotStatus ?: stringResource(R.string.relay_status_waiting)
                            relayState.hostRunning -> stringResource(R.string.relay_status_waiting)
                            else -> stringResource(R.string.relay_status_idle)
                        }
                        Text(statusText, color = if (relayState.clientConnected) Dash.Emerald else Dash.Muted, style = MaterialTheme.typography.bodyMedium)
                        val localIps = remember(relayState.hostRunning, relayState.autoPilotActive) {
                            RelayManager.localLanIps()
                        }
                        if (localIps.isNotEmpty() && (relayState.hostRunning || relayState.autoPilotActive)) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                stringResource(R.string.relay_host_ips, localIps.joinToString(" · ")),
                                color = Dash.Teal,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (relayState.bleBeaconActive || !relayState.wifiBandInfo.isNullOrBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (relayState.bleBeaconActive) {
                                    MiniStatusChip(stringResource(R.string.autopilot_ble_badge_on), Dash.Emerald)
                                }
                                relayState.wifiBandInfo?.let { band ->
                                    MiniStatusChip(stringResource(R.string.autopilot_band_badge, band), Dash.Teal)
                                }
                            }
                        }
                        relayState.lastError?.let { err ->
                            Spacer(Modifier.height(4.dp))
                            Text(err, color = Dash.Amber, style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.autopilot_always_ready_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text(stringResource(R.string.autopilot_always_ready_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = pocketAlwaysReady,
                                onCheckedChange = { on ->
                                    AppSettings.setPocketAlwaysReady(context, on)
                                    pocketAlwaysReady = on
                                    if (on) {
                                        BleAutoPilot.armBackgroundBleScan(context)
                                    } else {
                                        BleAutoPilot.disarmBackgroundBleScan(context)
                                    }
                                    checkTick++
                                },
                            )
                        }
                        Spacer(Modifier.height(14.dp))
                        if (relayState.hostRunning || relayState.autoPilotActive) {
                            AmberButton(stringResource(R.string.relay_stop_host), { stopPocketRelayService(context) })
                        } else {
                            GlowButton(stringResource(R.string.relay_start_host), { startPocketRelayService(context) })
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            DashLink(stringResource(R.string.home_open_hotspot)) { openHotspotSettings(context) }
                            DashLink(
                                if (btEnabled && !btName.isNullOrBlank()) {
                                    stringResource(R.string.relay_bt_set, btName!!)
                                } else {
                                    stringResource(R.string.relay_bt_pick)
                                },
                            ) { runWithBtPerm(pickCarBt) }
                        }
                    }

                    RelayTileCard {
                        Text(stringResource(R.string.relay_pocket_steps_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.relay_pocket_steps_body), color = Dash.Muted, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(8.dp))
                        DashLink(stringResource(R.string.autopilot_routines_btn)) {
                            AlertDialog.Builder(context)
                                .setTitle(R.string.autopilot_routines_title)
                                .setMessage(R.string.autopilot_routines_body)
                                .setPositiveButton(android.R.string.ok, null)
                                .show()
                        }
                    }
                }
            }

            AnimatedVisibility(visible = role == AppSettings.DeviceRole.CAR_DONGLE) {
                Column(Modifier.padding(top = 8.dp)) {
                    RelayTileCard {
                        Text(stringResource(R.string.setforget_title), color = Dash.Emerald, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(stringResource(R.string.setforget_dongle_body), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(12.dp))
                        GlowButton(stringResource(R.string.setforget_btn), { launchSetAndForget(AppSettings.DeviceRole.CAR_DONGLE) })
                    }

                    RelayTileCard {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.dongle_zero_recode_title), color = Dash.Emerald, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                                Text(stringResource(R.string.dongle_zero_recode_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = dongleZeroRecode,
                                onCheckedChange = { on ->
                                    AppSettings.setDongleZeroRecode(context, on)
                                    dongleZeroRecode = on
                                    checkTick++
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.dongle_native_waa_title), color = Dash.Emerald, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                                Text(stringResource(R.string.dongle_native_waa_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = dongleNativeWaa,
                                onCheckedChange = { on ->
                                    AppSettings.setDongleNativeWirelessAa(context, on)
                                    dongleNativeWaa = on
                                    if (!on) dev.caraalink.relay.WirelessAaRfcommResponder.stop()
                                    checkTick++
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.autopilot_toggle_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(stringResource(R.string.autopilot_toggle_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = autoPilot,
                                onCheckedChange = { on ->
                                    AppSettings.setAutoPilotEnabled(context, on)
                                    autoPilot = on
                                    checkTick++
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.autopilot_ble_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(stringResource(R.string.autopilot_ble_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = bleBeacon,
                                onCheckedChange = { on ->
                                    AppSettings.setAutoPilotBleEnabled(context, on)
                                    bleBeacon = on
                                    checkTick++
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.autopilot_power_wake_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(stringResource(R.string.autopilot_power_wake_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = powerWake,
                                onCheckedChange = { on ->
                                    AppSettings.setDongleAutoWakeOnPower(context, on)
                                    powerWake = on
                                    dev.caraalink.service.DonglePowerWakeJobService.sync(context)
                                    checkTick++
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(stringResource(R.string.autopilot_band_title), color = Dash.Muted, fontSize = 11.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                AppSettings.WifiBandPref.AUTO_5GHZ to stringResource(R.string.autopilot_band_auto),
                                AppSettings.WifiBandPref.BAND_5GHZ to stringResource(R.string.autopilot_band_5g),
                                AppSettings.WifiBandPref.BAND_2GHZ to stringResource(R.string.autopilot_band_2g),
                            ).forEach { (pref, label) ->
                                val active = wifiBand == pref
                                val pillShape = RoundedCornerShape(10.dp)
                                Text(
                                    label,
                                    color = if (active) Dash.Teal else Dash.Muted,
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.ExtraBold else FontWeight.Medium,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(pillShape)
                                        .background(if (active) Dash.Teal.copy(alpha = 0.16f) else Dash.Track)
                                        .border(1.dp, if (active) Dash.Teal else Dash.TileBorder, pillShape)
                                        .clickable {
                                            AppSettings.setAutoPilotWifiBand(context, pref)
                                            wifiBand = pref
                                        }
                                        .padding(vertical = 8.dp),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Dash.Track)
                                .clickable { runWithBtPerm(pickMainBt) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.autopilot_main_bt_title), color = Dash.Muted, fontSize = 11.sp)
                                Text(
                                    pairedMainName ?: stringResource(R.string.autopilot_main_bt_none),
                                    color = Dash.Text,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                )
                            }
                            Text(stringResource(R.string.relay_pin_edit), color = Dash.Teal, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.autopilot_kiosk_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(stringResource(R.string.autopilot_kiosk_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = kioskDim,
                                onCheckedChange = { on ->
                                    AppSettings.setDongleKioskDim(context, on)
                                    kioskDim = on
                                },
                            )
                        }
                        if (relayState.bleBeaconActive || relayState.nativeWaaActive || !relayState.wifiBandInfo.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (relayState.nativeWaaActive) {
                                    MiniStatusChip(stringResource(R.string.dongle_native_waa_badge_on), Dash.Emerald)
                                }
                                if (relayState.bleBeaconActive) {
                                    MiniStatusChip(stringResource(R.string.autopilot_ble_badge_on), Dash.Emerald)
                                }
                                relayState.wifiBandInfo?.let { band ->
                                    MiniStatusChip(stringResource(R.string.autopilot_band_badge, band), Dash.Teal)
                                }
                            }
                        }
                        relayState.autoPilotStatus?.let { st ->
                            Spacer(Modifier.height(8.dp))
                            Text(st, color = if (relayState.clientConnected) Dash.Emerald else Dash.Teal, style = MaterialTheme.typography.bodySmall)
                        }
                        if (autoPilot) {
                            Spacer(Modifier.height(10.dp))
                            if (relayState.autoPilotActive) {
                                AmberButton(stringResource(R.string.autopilot_stop_now), {
                                    stopDongleAutoPilotService(context)
                                })
                            } else {
                                GlowButton(stringResource(R.string.autopilot_start_now), {
                                    startDongleAutoPilotService(context)
                                })
                            }
                        }
                    }

                    RelayTileCard {
                        var savedIp by remember { mutableStateOf(AppSettings.relaySavedHostIp(context).orEmpty()) }
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                showPinEntryDialog(context, pin) { entered ->
                                    AppSettings.setRelayPin(context, entered)
                                    pin = entered
                                }
                            },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column {
                                Text(stringResource(R.string.relay_pin_match_label), color = Dash.Muted, fontSize = 12.sp)
                                Text(pin, color = Dash.Teal, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 4.sp)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Edit, contentDescription = null, tint = Dash.Teal, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.relay_pin_edit), color = Dash.Teal, fontWeight = FontWeight.Bold)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Dash.Track)
                                .clickable {
                                    showIpEntryDialog(context, savedIp) { entered ->
                                        AppSettings.setRelaySavedHostIp(context, entered.ifBlank { null })
                                        savedIp = entered
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.relay_manual_ip_label), color = Dash.Muted, fontSize = 11.sp)
                                Text(
                                    savedIp.ifBlank { stringResource(R.string.relay_manual_ip_auto) },
                                    color = Dash.Text,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                )
                            }
                            Text(stringResource(R.string.relay_pin_edit), color = Dash.Teal, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Spacer(Modifier.height(14.dp))
                        GlowButton(
                            if (probing) stringResource(R.string.relay_testing) else stringResource(R.string.relay_test_discover),
                            onClick = {
                                if (!probing) {
                                    probing = true
                                    probeStatus = null
                                    scope.launch {
                                        val found = withContext(Dispatchers.IO) { RelayManager.discoverHost(context, 2_500L) }
                                        probing = false
                                        probeStatus = if (found != null) {
                                            context.getString(R.string.relay_found_host, found.name, found.ip)
                                        } else {
                                            context.getString(R.string.relay_not_found_host)
                                        }
                                    }
                                }
                            },
                        )
                        if (probing) {
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Dash.Teal)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.relay_testing), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        probeStatus?.let { msg ->
                            Spacer(Modifier.height(10.dp))
                            Text(msg, color = Dash.Text, style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    RelayTileCard {
                        Text(stringResource(R.string.relay_dongle_steps_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.relay_dongle_steps_body), color = Dash.Muted, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            RelayTileCard {
                Row(
                    Modifier.fillMaxWidth().clickable {
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { DiagnosticLogger(context, "relay").shareAllLogsIntent() } }
                                .onSuccess { context.startActivity(Intent.createChooser(it, null)) }
                                .onFailure { Toast.makeText(context, it.toString(), Toast.LENGTH_LONG).show() }
                        }
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.relay_paired_logs_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Spacer(Modifier.height(3.dp))
                        Text(stringResource(R.string.relay_paired_logs_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.relay_paired_logs_btn), color = Dash.Teal, fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                }
            }

            RelayTileCard {
                Row(
                    Modifier.fillMaxWidth().clickable { onOpenNearby() },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.relay_builtin_wifi_title), color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Spacer(Modifier.height(3.dp))
                        Text(stringResource(R.string.relay_builtin_wifi_summary), color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.relay_builtin_wifi_open), color = Dash.Teal, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}

fun startPocketRelayService(context: Context) {
    context.startForegroundService(
        Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_START_POCKET_RELAY),
    )
}

fun stopPocketRelayService(context: Context) {
    context.startService(
        Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_STOP_POCKET_RELAY),
    )
}

fun startDongleAutoPilotService(context: Context) {
    context.startForegroundService(
        Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_START_AUTOPILOT_DONGLE),
    )
}

fun stopDongleAutoPilotService(context: Context) {
    context.startService(
        Intent(context, UsbLinkForegroundService::class.java).setAction(UsbLinkForegroundService.ACTION_STOP_AUTOPILOT_DONGLE),
    )
}

private fun showIpEntryDialog(context: Context, current: String, onSaved: (String) -> Unit) {
    val input = EditText(context).apply {
        setText(current)
        hint = "192.168.43.1"
    }
    AlertDialog.Builder(context)
        .setTitle(R.string.relay_manual_ip_label)
        .setMessage(R.string.relay_manual_ip_body)
        .setView(input)
        .setPositiveButton(R.string.save) { _, _ ->
            onSaved(input.text.toString().trim())
        }
        .setNeutralButton(R.string.clear) { _, _ ->
            onSaved("")
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}

private fun showPinEntryDialog(context: Context, current: String, onSaved: (String) -> Unit) {
    val input = EditText(context).apply {
        setText(current)
        inputType = InputType.TYPE_CLASS_NUMBER
        hint = "1234"
    }
    AlertDialog.Builder(context)
        .setTitle(R.string.relay_pin_dialog_title)
        .setMessage(R.string.relay_pin_dialog_body)
        .setView(input)
        .setPositiveButton(R.string.save) { _, _ ->
            val v = input.text.toString().trim()
            if (v.length in 4..8) {
                onSaved(v)
            } else {
                Toast.makeText(context, context.getString(R.string.relay_pin_invalid), Toast.LENGTH_SHORT).show()
            }
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}

@Composable
private fun RoleOptionCard(
    icon: Painter,
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(shape)
            .background(Dash.Tile)
            .border(1.5.dp, if (selected) Dash.Teal else Dash.TileBorder, shape)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) Dash.Teal else Dash.Muted, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Dash.Text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.height(2.dp))
            Text(summary, color = Dash.Muted, style = MaterialTheme.typography.bodySmall)
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Rounded.Check, contentDescription = null, tint = Dash.Teal, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
private fun MiniStatusChip(text: String, color: androidx.compose.ui.graphics.Color) {
    val shape = RoundedCornerShape(10.dp)
    Text(
        text,
        color = color,
        fontSize = 11.sp,
        fontWeight = FontWeight.ExtraBold,
        modifier = Modifier
            .clip(shape)
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.5f), shape)
            .padding(horizontal = 9.dp, vertical = 4.dp),
    )
}

@Composable
private fun RelayTileCard(content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, Dash.TileBorder, shape)
            .padding(16.dp),
    ) {
        content()
    }
}
