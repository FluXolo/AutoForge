package dev.caraalink.ui

import android.content.Intent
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import dev.caraalink.diagnostics.DriveHealthStore
import dev.caraalink.ui.theme.Dash
import java.util.Locale

private fun gradeColor(grade: String): Color = when (grade) {
    "A+" -> Dash.Emerald
    "A" -> Dash.Teal
    "B" -> Dash.Amber
    else -> Color(0xFFEF5350)
}

/**
 * Compact one-tap Drive Health badge shown on HomeScreen right after a completed drive.
 */
@Composable
fun DriveHealthBadgeCard(
    report: DriveHealthStore.DriveReport,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = gradeColor(report.grade)
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Dash.Tile)
            .border(1.dp, accent.copy(alpha = 0.45f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(accent.copy(alpha = 0.18f))
                .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(report.grade, color = accent, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.health_badge_title, report.carName, DriveHealthStore.formatDuration(report.durationSec)),
                color = Dash.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
            val kbpsTxt = if (report.avgKbps > 0.0) {
                String.format(Locale.US, "%.1f Mbps", report.avgKbps / 1000.0)
            } else {
                "--"
            }
            Text(
                stringResource(
                    R.string.health_badge_metrics,
                    report.framesDropped,
                    kbpsTxt,
                    String.format(Locale.US, "%.1f°C", report.peakTempC),
                ),
                color = Dash.Muted,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        Text(
            stringResource(R.string.health_badge_open),
            color = accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.ExtraBold,
        )
    }
}

/**
 * Full One-Tap Drive Health Report inspection & sharing dialog.
 */
@Composable
fun DriveHealthReportDialog(
    history: List<DriveHealthStore.DriveReport>,
    onDismiss: () -> Unit,
    onClearHistory: () -> Unit,
) {
    val context = LocalContext.current
    if (history.isEmpty()) {
        onDismiss()
        return
    }
    var selectedIdx by remember { mutableIntStateOf(0) }
    val report = history[selectedIdx.coerceIn(0, history.lastIndex)]
    val accent = gradeColor(report.grade)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Dash.Tile,
        titleContentColor = Dash.Text,
        textContentColor = Dash.Text,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(accent.copy(alpha = 0.2f))
                        .border(1.dp, accent, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text("${report.grade} · ${report.score}/100", color = accent, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(stringResource(R.string.health_dialog_title), fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
                    Text("${report.carName} · ${report.linkType}", color = Dash.Muted, fontSize = 12.sp)
                }
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (history.size > 1) {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        history.take(4).forEachIndexed { idx, item ->
                            val active = idx == selectedIdx
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) Dash.Teal.copy(alpha = 0.18f) else Dash.Track)
                                    .border(1.dp, if (active) Dash.Teal else Dash.TileBorder, RoundedCornerShape(8.dp))
                                    .clickable { selectedIdx = idx }
                                    .padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    if (idx == 0) "Latest (${item.grade})" else "#${idx + 1} (${item.grade})",
                                    color = if (active) Dash.Teal else Dash.Muted,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }

                HealthMetricRow(stringResource(R.string.health_row_uptime), DriveHealthStore.formatDuration(report.durationSec))
                HealthMetricRow(stringResource(R.string.health_row_interface), "${report.projectionMode} · ${report.audioMode}")
                HealthMetricRow(
                    stringResource(R.string.health_row_frames),
                    "${report.framesSent} sent · ${report.framesDropped} dropped (${String.format(Locale.US, "%.2f%%", report.dropRatePct)})",
                )
                HealthMetricRow(
                    stringResource(R.string.health_row_bitrate),
                    if (report.avgKbps > 0.0) {
                        "${report.avgKbps.toInt()} kbps avg (${report.minKbps.toInt()}-${report.maxKbps.toInt()}) · ${report.stabilityPct.toInt()}%"
                    } else {
                        "--"
                    },
                )
                HealthMetricRow(
                    stringResource(R.string.health_row_fps),
                    if (report.avgFps > 0.0) String.format(Locale.US, "%.1f fps · %d keyframes", report.avgFps, report.keyframesRequested)
                    else "${report.keyframesRequested} keyframes",
                )
                HealthMetricRow(
                    stringResource(R.string.health_row_reconnects),
                    "${report.aaReconnects} AA · ${report.usbReconnects} USB · ${report.audioUnderruns} audio",
                )
                HealthMetricRow(
                    stringResource(R.string.health_row_thermal),
                    "${String.format(Locale.US, "%.1f°C -> %.1f°C", report.startTempC, report.peakTempC)} (${report.thermalHeadroom})",
                )
                if (report.tip.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        report.tip,
                        color = accent,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(accent.copy(alpha = 0.1f))
                            .padding(10.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "AutoForge Drive Health Report (${report.grade})")
                    putExtra(Intent.EXTRA_TEXT, DriveHealthStore.formatShareText(report))
                }
                context.startActivity(Intent.createChooser(share, null))
            }) {
                Text(stringResource(R.string.health_share_btn), color = Dash.Teal, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    onClearHistory()
                    onDismiss()
                }) {
                    Text(stringResource(R.string.clear), color = Dash.Muted)
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.ok), color = Dash.Text, fontWeight = FontWeight.Bold)
                }
            }
        },
    )
}

@Composable
private fun HealthMetricRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = Dash.Muted, fontSize = 12.sp)
        Spacer(Modifier.width(8.dp))
        Text(value, color = Dash.Text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}
