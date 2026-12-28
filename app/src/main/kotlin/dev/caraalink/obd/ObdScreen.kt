package dev.caraalink.obd

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.AmberButton
import dev.caraalink.ui.DashGroup
import dev.caraalink.ui.GlowButton
import dev.caraalink.ui.SettingsRow
import dev.caraalink.ui.SettingsSectionHeader
import dev.caraalink.ui.SettingsSwitchRow
import dev.caraalink.ui.SubScreen
import dev.caraalink.ui.pickBluetoothDevice
import dev.caraalink.ui.theme.Dash
import java.util.Locale

@Composable
fun ObdScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val snap by ObdManager.snapshot.collectAsState()
    var savedName by remember { mutableStateOf(AppSettings.obdDeviceName(context)) }
    var savedAddr by remember { mutableStateOf(AppSettings.obdDeviceAddress(context)) }
    var autoConnect by remember { mutableStateOf(AppSettings.obdAutoConnect(context)) }
    var aaOverlay by remember { mutableStateOf(AppSettings.obdAaOverlay(context)) }
    var scanningDtcs by remember { mutableStateOf(false) }

    val openPicker = {
        pickBluetoothDevice(context, titleRes = R.string.obd_pick_adapter_title) { name, addr ->
            AppSettings.setObdDevice(context, name, addr)
            savedName = name
            savedAddr = addr
        }
    }
    val btPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            openPicker()
        } else {
            Toast.makeText(context, context.getString(R.string.settings_bt_need_perm), Toast.LENGTH_LONG).show()
        }
    }
    val runWithBtPerm: (() -> Unit) -> Unit = { action ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            action()
        }
    }

    SubScreen(stringResource(R.string.obd_screen_title), onBack) {
        // Adapter status & connection card
        DashGroup {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val dotColor = when (snap.state) {
                        ObdManager.State.CONNECTED, ObdManager.State.DEMO -> Dash.Emerald
                        ObdManager.State.CONNECTING, ObdManager.State.INITIALIZING -> Dash.Amber
                        ObdManager.State.ERROR -> Dash.Teal
                        ObdManager.State.DISCONNECTED -> Dash.Muted
                    }
                    Box(Modifier.size(10.dp).clip(CircleShape).background(dotColor))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            snap.deviceName.ifBlank { savedName ?: stringResource(R.string.obd_no_adapter) },
                            color = Dash.Text,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Text(
                            snap.lastError ?: snap.statusMessage.ifBlank { stringResource(R.string.obd_status_idle) },
                            color = if (snap.lastError != null) Dash.Amber else Dash.Muted,
                            fontSize = 12.sp,
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                if (snap.isLive || snap.state == ObdManager.State.CONNECTING || snap.state == ObdManager.State.INITIALIZING) {
                    AmberButton(stringResource(R.string.obd_disconnect), { ObdManager.stop() })
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f)) {
                            GlowButton(stringResource(R.string.obd_connect), {
                                val addr = savedAddr
                                if (addr.isNullOrBlank()) {
                                    runWithBtPerm(openPicker)
                                } else {
                                    runWithBtPerm { ObdManager.connect(context, addr, savedName ?: addr) }
                                }
                            })
                        }
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(Dash.Track)
                                .border(1.dp, Dash.TileBorder, RoundedCornerShape(14.dp))
                                .clickable { ObdManager.startDemo() }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(stringResource(R.string.obd_demo_btn), color = Dash.Teal, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                        }
                    }
                }
            }
        }

        // Adapter settings
        SettingsSectionHeader(stringResource(R.string.obd_section_setup))
        DashGroup {
            SettingsRow(
                icon = painterResource(R.drawable.ic_devices),
                label = stringResource(R.string.obd_adapter_row),
                supporting = if (!savedName.isNullOrBlank()) "$savedName ($savedAddr)" else stringResource(R.string.obd_adapter_pick_hint),
                onClick = { runWithBtPerm(openPicker) },
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_car),
                label = stringResource(R.string.obd_auto_connect_title),
                supporting = stringResource(R.string.obd_auto_connect_summary),
                checked = autoConnect,
                onCheckedChange = { on ->
                    AppSettings.setObdAutoConnect(context, on)
                    autoConnect = on
                },
                onRowClick = {
                    val next = !autoConnect
                    AppSettings.setObdAutoConnect(context, next)
                    autoConnect = next
                },
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_tune),
                label = stringResource(R.string.obd_aa_overlay_title),
                supporting = stringResource(R.string.obd_aa_overlay_summary),
                checked = aaOverlay,
                onCheckedChange = { on ->
                    AppSettings.setObdAaOverlay(context, on)
                    aaOverlay = on
                },
                onRowClick = {
                    val next = !aaOverlay
                    AppSettings.setObdAaOverlay(context, next)
                    aaOverlay = next
                },
            )
        }

        // Live Gauges Grid
        SettingsSectionHeader(stringResource(R.string.obd_section_gauges))
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ObdGaugeTile(
                    label = stringResource(R.string.obd_gauge_rpm),
                    value = snap.rpm?.toString() ?: "--",
                    unit = "RPM",
                    accent = if ((snap.rpm ?: 0) >= 5000) Dash.Amber else Dash.Teal,
                    modifier = Modifier.weight(1f),
                )
                ObdGaugeTile(
                    label = stringResource(R.string.obd_gauge_coolant),
                    value = snap.coolantC?.let { "$it°C" } ?: "--",
                    unit = if ((snap.coolantC ?: 0) >= 105) "HIGH" else "ECT",
                    accent = if ((snap.coolantC ?: 0) >= 105) Dash.Amber else Dash.Emerald,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ObdGaugeTile(
                    label = stringResource(R.string.obd_gauge_boost),
                    value = snap.boostPsi?.let {
                        val s = if (it >= 0.0) "+" else ""
                        "$s${String.format(Locale.US, "%.1f", it)}"
                    } ?: "--",
                    unit = "PSI",
                    accent = Dash.Teal,
                    modifier = Modifier.weight(1f),
                )
                ObdGaugeTile(
                    label = stringResource(R.string.obd_gauge_voltage),
                    value = snap.batteryVolts?.let { String.format(Locale.US, "%.1fV", it) } ?: "--",
                    unit = if ((snap.batteryVolts ?: 14.0) < 12.0) "LOW" else "BAT",
                    accent = if ((snap.batteryVolts ?: 14.0) < 12.0) Dash.Amber else Dash.Emerald,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ObdGaugeTile(
                    label = stringResource(R.string.obd_gauge_fuel_trim),
                    value = snap.stftPct?.let {
                        val s = if (it >= 0.0) "+" else ""
                        "$s${String.format(Locale.US, "%.1f%%", it)}"
                    } ?: "--",
                    unit = snap.ltftPct?.let { "LT ${String.format(Locale.US, "%+.1f%%", it)}" } ?: "STFT",
                    accent = Dash.Text,
                    modifier = Modifier.weight(1f),
                )
                ObdGaugeTile(
                    label = stringResource(R.string.obd_gauge_load),
                    value = snap.engineLoadPct?.let { "${it.toInt()}%" } ?: "--",
                    unit = snap.throttlePct?.let { "THR ${it.toInt()}%" } ?: "LOAD",
                    accent = Dash.Text,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Fault Codes (DTC Reader + Safety-Gated Mode 04 Clear)
        SettingsSectionHeader(stringResource(R.string.obd_section_dtcs))
        DashGroup {
            Column(Modifier.padding(16.dp)) {
                val allDtcs = snap.storedDtcs + snap.pendingDtcs
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (allDtcs.isEmpty()) stringResource(R.string.obd_dtc_none)
                            else stringResource(R.string.obd_dtc_found, allDtcs.size),
                            color = if (allDtcs.isEmpty()) Dash.Emerald else Dash.Amber,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 15.sp,
                        )
                        Text(
                            if (snap.milOn) stringResource(R.string.obd_mil_on) else stringResource(R.string.obd_mil_off),
                            color = Dash.Muted,
                            fontSize = 12.sp,
                        )
                    }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Dash.Teal.copy(alpha = 0.16f))
                            .border(1.dp, Dash.Teal.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            .clickable(enabled = snap.isLive && !scanningDtcs) {
                                scanningDtcs = true
                                ObdManager.requestReadDtcs { stored, pending ->
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                                        scanningDtcs = false
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.obd_dtc_scan_done, stored.size + pending.size),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                    ) {
                        Text(
                            if (scanningDtcs) stringResource(R.string.obd_scanning) else stringResource(R.string.obd_scan_dtcs_btn),
                            color = if (snap.isLive) Dash.Teal else Dash.Muted,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 12.sp,
                        )
                    }
                }

                for (dtc in allDtcs) {
                    Spacer(Modifier.height(10.dp))
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Dash.Track)
                            .border(1.dp, Dash.Amber.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(dtc.code, color = Dash.Amber, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                            Text(
                                if (dtc.pending) "${dtc.category} · Pending" else dtc.category,
                                color = Dash.Muted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(dtc.description, color = Dash.Text, style = MaterialTheme.typography.bodySmall)
                    }
                }

                if (snap.isLive && allDtcs.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    AmberButton(stringResource(R.string.obd_clear_dtcs_btn), {
                        AlertDialog.Builder(context)
                            .setTitle(R.string.obd_clear_confirm_title)
                            .setMessage(R.string.obd_clear_confirm_body)
                            .setPositiveButton(R.string.obd_clear_confirm_action) { _, _ ->
                                ObdManager.requestClearDtcs { ok ->
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                                        Toast.makeText(
                                            context,
                                            context.getString(if (ok) R.string.obd_clear_ok else R.string.obd_clear_fail),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    })
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun ObdGaugeTile(
    label: String,
    value: String,
    unit: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, Dash.TileBorder, shape)
            .padding(14.dp),
    ) {
        Text(label, color = Dash.Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(value, color = accent, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
        Text(unit, color = Dash.Muted, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}
