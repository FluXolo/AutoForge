package dev.caraalink.ui

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.MainActivity
import dev.caraalink.R
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.diagnostics.PreFlightChecker
import dev.caraalink.diagnostics.PreFlightFix
import dev.caraalink.diagnostics.PreFlightReport
import dev.caraalink.diagnostics.PreFlightStatus
import dev.caraalink.ui.theme.Dash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PreFlightChecklistCard(
    report: PreFlightReport,
    onRefresh: () -> Unit,
    onOpenRelay: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        onRefresh()
    }

    val shape = RoundedCornerShape(16.dp)
    val accent = when {
        report.allReady -> Dash.Emerald
        report.items.any { it.status == PreFlightStatus.FAIL } -> Dash.Teal
        else -> Dash.Amber
    }

    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, accent.copy(alpha = 0.42f), shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Box(
                    Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(accent),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(R.string.preflight_title),
                    color = Dash.Text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (report.allReady) {
                        stringResource(R.string.preflight_all_ready, report.okCount, report.items.size)
                    } else {
                        stringResource(R.string.preflight_issues, report.issueCount)
                    },
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
            }
            Icon(
                if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = Dash.Muted,
                modifier = Modifier.size(20.dp),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
                report.items.forEachIndexed { idx, item ->
                    if (idx > 0) Spacer(Modifier.height(8.dp))
                    val dot = when (item.status) {
                        PreFlightStatus.OK -> Dash.Emerald
                        PreFlightStatus.WARN -> Dash.Amber
                        PreFlightStatus.FAIL -> Dash.Teal
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(dot),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.title, color = Dash.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text(item.detail, color = Dash.Muted, style = MaterialTheme.typography.bodySmall, fontSize = 11.sp)
                        }
                        item.fix?.let { fix ->
                            Spacer(Modifier.width(8.dp))
                            val label = when (fix) {
                                PreFlightFix.PROBE_USB -> stringResource(R.string.preflight_fix_connect)
                                PreFlightFix.GRANT_SHIZUKU, PreFlightFix.REQUEST_WIRELESS_PERMS -> stringResource(R.string.preflight_fix_grant)
                                PreFlightFix.OPEN_SHIZUKU, PreFlightFix.OPEN_BT_SETTINGS -> stringResource(R.string.preflight_fix_open)
                                PreFlightFix.START_AA_SERVER -> stringResource(R.string.preflight_fix_start)
                                PreFlightFix.FIX_BATTERY -> stringResource(R.string.preflight_fix_allow)
                                PreFlightFix.FIX_POWER_SAVE -> stringResource(R.string.preflight_fix_disable_ps)
                                PreFlightFix.ENABLE_SET_AND_FORGET -> stringResource(R.string.preflight_fix_enable)
                            }
                            val pillShape = RoundedCornerShape(10.dp)
                            Box(
                                Modifier
                                    .clip(pillShape)
                                    .background(dot.copy(alpha = 0.16f))
                                    .border(1.dp, dot.copy(alpha = 0.5f), pillShape)
                                    .clickable {
                                        when (fix) {
                                            PreFlightFix.PROBE_USB -> {
                                                val ok = MainActivity.probeAttachedUsbAccessory(context, acceptAny = true)
                                                if (!ok) {
                                                    scope.launch {
                                                        val rec = withContext(Dispatchers.IO) {
                                                            dev.caraalink.service.PowerSaveGuard.recoverStuckUsbPort(context)
                                                        }
                                                        Toast.makeText(context, rec.detail, Toast.LENGTH_LONG).show()
                                                        onRefresh()
                                                    }
                                                } else {
                                                    onRefresh()
                                                }
                                            }
                                            PreFlightFix.GRANT_SHIZUKU -> {
                                                HeadUnitAutoStart.requestPermission()
                                                onRefresh()
                                            }
                                            PreFlightFix.OPEN_SHIZUKU -> {
                                                val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                                if (launch != null) {
                                                    context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                                } else {
                                                    Toast.makeText(context, context.getString(R.string.home_shizuku_not_running), Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                            PreFlightFix.START_AA_SERVER -> {
                                                if (HeadUnitAutoStart.isShizukuReady()) {
                                                    scope.launch {
                                                        withContext(Dispatchers.IO) { HeadUnitAutoStart.startManual(context) }
                                                        onRefresh()
                                                    }
                                                } else {
                                                    AndroidAutoServer.openSettings(context)
                                                }
                                            }
                                            PreFlightFix.FIX_BATTERY -> openBatteryOptimizationSettings(context)
                                            PreFlightFix.FIX_POWER_SAVE -> {
                                                if (HeadUnitAutoStart.isShizukuReady()) {
                                                    scope.launch {
                                                        val off = withContext(Dispatchers.IO) {
                                                            dev.caraalink.service.PowerSaveGuard.disablePowerSaveNow(context)
                                                        }
                                                        if (off) {
                                                            Toast.makeText(context, context.getString(R.string.power_save_paused_toast), Toast.LENGTH_SHORT).show()
                                                        } else {
                                                            dev.caraalink.service.PowerSaveGuard.openBatterySaverSettings(context)
                                                        }
                                                        onRefresh()
                                                    }
                                                } else {
                                                    dev.caraalink.service.PowerSaveGuard.openBatterySaverSettings(context)
                                                }
                                            }
                                            PreFlightFix.REQUEST_WIRELESS_PERMS -> {
                                                permLauncher.launch(PreFlightChecker.requiredWirelessPermissions(report.role))
                                            }
                                            PreFlightFix.OPEN_BT_SETTINGS -> {
                                                runCatching {
                                                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                                }
                                            }
                                            PreFlightFix.ENABLE_SET_AND_FORGET -> {
                                                onOpenRelay?.invoke()
                                            }
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(label, color = dot, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }
                }
            }
        }
    }
}
