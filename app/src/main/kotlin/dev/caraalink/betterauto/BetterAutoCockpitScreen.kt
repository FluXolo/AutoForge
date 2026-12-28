package dev.caraalink.betterauto

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import dev.caraalink.aa.DayNightController
import dev.caraalink.aa.NightMode
import dev.caraalink.audio.ShizukuAudioRouter
import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.PerfStats
import dev.caraalink.obd.ObdManager
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private data class CockpitPalette(
    val bg: Color,
    val rail: Color,
    val surface: Color,
    val surface2: Color,
    val line: Color,
    val text: Color,
    val text2: Color,
    val accent: Color,
    val emerald: Color,
    val amber: Color,
    val isDark: Boolean,
)

private val NightPalette = CockpitPalette(
    bg = Color(0xFF0A0C10),
    rail = Color(0xFF101319),
    surface = Color(0xFF161A22),
    surface2 = Color(0xFF1E242F),
    line = Color(0xFF2B3240),
    text = Color(0xFFF4F6FA),
    text2 = Color(0xFF9AA4B6),
    accent = Color(0xFFE85D3F),
    emerald = Color(0xFF22C55E),
    amber = Color(0xFFFBBF24),
    isDark = true,
)

private val DayPalette = CockpitPalette(
    bg = Color(0xFFF1F3F7),
    rail = Color(0xFFE5E9F0),
    surface = Color(0xFFFFFFFF),
    surface2 = Color(0xFFF3F5F9),
    line = Color(0xFFD5DCE6),
    text = Color(0xFF111827),
    text2 = Color(0xFF5A6577),
    accent = Color(0xFFD84727),
    emerald = Color(0xFF15803D),
    amber = Color(0xFFD97706),
    isDark = false,
)

private enum class CockpitGlyph {
    HOME, MUSIC, COMPASS, PHONE, BELL, GAUGE,
    PLAY, PAUSE, PREV, NEXT, VOL_UP, VOL_DOWN,
    MOON, SUN, EYE_OFF, SWITCH_AA,
}

/**
 * Full-screen responsive Car Cockpit UI inspired by Simone Luconi's BetterAuto (GPL-3.0).
 * Designed for wide automotive dashboards (e.g. 1760x720 Geely Emgrand), standard 1280x720,
 * and portrait panels — calm typography, huge road-safe hit targets, tabular numbers, Day/Night themes.
 */
@Composable
fun BetterAutoCockpitRoot(
    onSwitchToAndroidAuto: () -> Unit,
    previewMode: Boolean = false,
    onExitPreview: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val activeTab by BetterAutoState.activeTab.collectAsState()
    val nowPlaying by BetterAutoState.nowPlaying.collectAsState()
    val notifications by BetterAutoState.notifications.collectAsState()
    val trip by BetterAutoState.trip.collectAsState()
    val nightOverride by BetterAutoState.nightOverride.collectAsState()
    val privacyMode by BetterAutoState.privacyMode.collectAsState()
    val quietMode by BetterAutoState.quietMode.collectAsState()
    val banner by BetterAutoState.statusBanner.collectAsState()
    val dayNightState by DayNightController.state.collectAsState()
    val obdState by ObdManager.snapshot.collectAsState()
    val audioState by ShizukuAudioRouter.state.collectAsState()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var liveStats by remember { mutableStateOf(PerfStats.summary()) }
    var battery by remember { mutableStateOf(BetterAutoState.readPhoneBattery(context)) }
    var connSnap by remember { mutableStateOf(ConnectionStateHolder.snapshot) }
    var useMph by remember { mutableStateOf(AppSettings.betterAutoUseMph(context)) }

    DisposableEffect(Unit) {
        BetterAutoState.acquire(context)
        val main = Handler(Looper.getMainLooper())
        val listener: (dev.caraalink.connection.ConnectionSnapshot) -> Unit = { s ->
            main.post { connSnap = s }
        }
        ConnectionStateHolder.addListener(listener)
        onDispose {
            ConnectionStateHolder.removeListener(listener)
            BetterAutoState.release()
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            liveStats = PerfStats.summary()
            battery = BetterAutoState.readPhoneBattery(context)
            useMph = AppSettings.betterAutoUseMph(context)
            delay(1_000L)
        }
    }

    val autoDark = remember(nowMs, dayNightState) {
        if (dayNightState.source != "idle") dayNightState.isNight else (NightMode.current(context) ?: true)
    }
    val isDark = nightOverride ?: autoDark
    val dimAlpha = if (nightOverride == false) 0f else dayNightState.dimAlpha
    val p = if (isDark) NightPalette else DayPalette

    val timeText = remember(nowMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs))
    }
    val dateText = remember(nowMs) {
        SimpleDateFormat("EEE, d MMM", Locale.getDefault()).format(Date(nowMs))
    }

    val speedValue = if (useMph) (trip.speedKmh * 0.621371f).roundToInt() else trip.speedKmh.roundToInt()
    val speedUnit = if (useMph) "mph" else "km/h"

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(p.bg),
    ) {
        val compact = maxWidth < 740.dp
        Row(Modifier.fillMaxSize()) {
            // Left App Rail (BetterAuto / Audi MMI calm vertical dock)
            CockpitRail(
                palette = p,
                activeTab = activeTab,
                unreadCount = if (quietMode) 0 else notifications.size,
                compact = compact,
                onSelect = { BetterAutoState.selectTab(it) },
            )

            // Right main column: Status bar + Active screen
            Column(Modifier.weight(1f).fillMaxHeight()) {
                CockpitStatusBar(
                    palette = p,
                    timeText = timeText,
                    speedText = if (trip.hasFix) "$speedValue $speedUnit" else null,
                    linkLabel = when {
                        previewMode -> stringResource(R.string.ba_preview_tag)
                        connSnap.link == CarLink.CABLE -> stringResource(R.string.link_cable_short)
                        connSnap.link == CarLink.WIRELESS -> stringResource(R.string.link_wireless_short)
                        else -> "AutoForge"
                    },
                    batteryPct = battery.percent,
                    isDark = isDark,
                    privacyMode = privacyMode,
                    onToggleTheme = { BetterAutoState.toggleNightOverride(isDark) },
                    onSwitchToAa = if (previewMode && onExitPreview != null) onExitPreview else onSwitchToAndroidAuto,
                    switchLabel = if (previewMode) stringResource(R.string.ba_close_preview) else stringResource(R.string.ba_switch_aa),
                )

                Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    when (activeTab) {
                        BetterAutoTab.HOME -> HomeCockpitTab(
                            palette = p,
                            compact = compact,
                            timeText = timeText,
                            dateText = dateText,
                            trip = trip,
                            useMph = useMph,
                            nowPlaying = nowPlaying,
                            notifications = notifications,
                            privacyMode = privacyMode,
                            onOpenTab = { BetterAutoState.selectTab(it) },
                            onSwitchToAa = onSwitchToAndroidAuto,
                        )
                        BetterAutoTab.MUSIC -> MusicCockpitTab(
                            palette = p,
                            nowPlaying = nowPlaying,
                        )
                        BetterAutoTab.MAP_TRIP -> MapTripCockpitTab(
                            palette = p,
                            trip = trip,
                            useMph = useMph,
                            onResetTrip = { BetterAutoState.resetTrip() },
                            onSwitchToAa = onSwitchToAndroidAuto,
                        )
                        BetterAutoTab.PHONE -> PhoneCockpitTab(
                            palette = p,
                            compact = compact,
                        )
                        BetterAutoTab.NOTIFICATIONS -> NotificationsCockpitTab(
                            palette = p,
                            notifications = notifications,
                            privacyMode = privacyMode,
                            quietMode = quietMode,
                            onTogglePrivacy = { BetterAutoState.setPrivacyMode(context, !privacyMode) },
                            onToggleQuiet = { BetterAutoState.setQuietMode(context, !quietMode) },
                        )
                        BetterAutoTab.VITALS -> VitalsCockpitTab(
                            palette = p,
                            liveStats = liveStats,
                            battery = battery,
                            obd = obdState,
                            audio = audioState,
                            carName = connSnap.carName ?: connSnap.carModel ?: "Car Display",
                            linkName = when (connSnap.link) {
                                CarLink.CABLE -> stringResource(R.string.link_cable_short)
                                CarLink.WIRELESS -> connSnap.wirelessProtocol ?: stringResource(R.string.link_wireless_short)
                                CarLink.NONE -> if (previewMode) stringResource(R.string.ba_preview_tag) else "Standby"
                            },
                            useMph = useMph,
                            onToggleUnits = {
                                val next = !useMph
                                AppSettings.setBetterAutoUseMph(context, next)
                                useMph = next
                            },
                            onScanDtcs = {
                                ObdManager.requestReadDtcs { stored, pending ->
                                    BetterAutoState.showBanner("OBD-II: ${stored.size + pending.size} fault code(s)")
                                }
                            },
                            onSwitchToAa = onSwitchToAndroidAuto,
                        )
                    }

                    // Transient status toast pill (e.g. Quick Reply sent)
                    banner?.let { msg ->
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 8.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(p.accent)
                                .padding(horizontal = 22.dp, vertical = 10.dp),
                        ) {
                            Text(msg, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
        if (dimAlpha > 0.01f) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = dimAlpha)),
            )
        }
    }
}

@Composable
private fun CockpitRail(
    palette: CockpitPalette,
    activeTab: BetterAutoTab,
    unreadCount: Int,
    compact: Boolean,
    onSelect: (BetterAutoTab) -> Unit,
) {
    val railWidth = if (compact) 74.dp else 88.dp
    val tabs = listOf(
        BetterAutoTab.HOME to CockpitGlyph.HOME,
        BetterAutoTab.MUSIC to CockpitGlyph.MUSIC,
        BetterAutoTab.MAP_TRIP to CockpitGlyph.COMPASS,
        BetterAutoTab.PHONE to CockpitGlyph.PHONE,
        BetterAutoTab.NOTIFICATIONS to CockpitGlyph.BELL,
        BetterAutoTab.VITALS to CockpitGlyph.GAUGE,
    )
    Column(
        Modifier
            .width(railWidth)
            .fillMaxHeight()
            .background(palette.rail)
            .border(1.dp, palette.line),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        for ((tab, glyph) in tabs) {
            val selected = tab == activeTab
            Box(
                Modifier
                    .size(if (compact) 54.dp else 62.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (selected) palette.accent.copy(alpha = 0.22f) else Color.Transparent)
                    .border(
                        width = if (selected) 2.dp else 0.dp,
                        color = if (selected) palette.accent else Color.Transparent,
                        shape = RoundedCornerShape(18.dp),
                    )
                    .clickable { onSelect(tab) },
                contentAlignment = Alignment.Center,
            ) {
                CockpitIcon(
                    glyph = glyph,
                    tint = if (selected) palette.accent else palette.text2,
                    size = 28.dp,
                )
                if (tab == BetterAutoTab.NOTIFICATIONS && unreadCount > 0) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(palette.accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            unreadCount.coerceAtMost(9).toString(),
                            color = Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CockpitStatusBar(
    palette: CockpitPalette,
    timeText: String,
    speedText: String?,
    linkLabel: String,
    batteryPct: Int,
    isDark: Boolean,
    privacyMode: Boolean,
    onToggleTheme: () -> Unit,
    onSwitchToAa: () -> Unit,
    switchLabel: String,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(58.dp)
            .background(palette.rail.copy(alpha = 0.85f))
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = timeText,
            style = TextStyle(
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFeatureSettings = "tnum",
            ),
        )
        Spacer(Modifier.width(12.dp))
        StatusPill(text = linkLabel, accent = palette.emerald)
        if (speedText != null) {
            Spacer(Modifier.width(8.dp))
            StatusPill(text = speedText, accent = palette.accent)
        }
        if (privacyMode) {
            Spacer(Modifier.width(8.dp))
            CockpitIcon(CockpitGlyph.EYE_OFF, palette.amber, 20.dp)
        }
        Spacer(Modifier.weight(1f))
        if (batteryPct in 0..100) {
            Text(
                "$batteryPct%",
                style = TextStyle(
                    color = palette.text2,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
            )
            Spacer(Modifier.width(12.dp))
        }
        // Day/Night toggle button
        Box(
            Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(palette.surface2)
                .border(1.dp, palette.line, CircleShape)
                .clickable(onClick = onToggleTheme),
            contentAlignment = Alignment.Center,
        ) {
            CockpitIcon(
                glyph = if (isDark) CockpitGlyph.SUN else CockpitGlyph.MOON,
                tint = palette.amber,
                size = 20.dp,
            )
        }
        Spacer(Modifier.width(10.dp))
        // Instant Switch to Android Auto pill
        Row(
            Modifier
                .clip(RoundedCornerShape(22.dp))
                .background(palette.accent.copy(alpha = 0.18f))
                .border(1.dp, palette.accent.copy(alpha = 0.65f), RoundedCornerShape(22.dp))
                .clickable(onClick = onSwitchToAa)
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CockpitIcon(CockpitGlyph.SWITCH_AA, palette.accent, 18.dp)
            Spacer(Modifier.width(6.dp))
            Text(switchLabel, color = palette.accent, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}

@Composable
private fun StatusPill(text: String, accent: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.16f))
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            style = TextStyle(
                color = accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

@Composable
private fun HomeCockpitTab(
    palette: CockpitPalette,
    compact: Boolean,
    timeText: String,
    dateText: String,
    trip: TripGpsState,
    useMph: Boolean,
    nowPlaying: NowPlayingState,
    notifications: List<CarNotifItem>,
    privacyMode: Boolean,
    onOpenTab: (BetterAutoTab) -> Unit,
    onSwitchToAa: () -> Unit,
) {
    val context = LocalContext.current
    val speedVal = if (useMph) (trip.speedKmh * 0.621371f).roundToInt() else trip.speedKmh.roundToInt()
    val speedUnit = if (useMph) "mph" else "km/h"
    val distVal = if (useMph) trip.distanceMeters / 1609.344 else trip.distanceMeters / 1000.0
    val distUnit = if (useMph) "mi" else "km"

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // Left big tile: Live Road Map with floating Clock + Speedometer + Trip pills!
        Box(
            Modifier
                .weight(1.1f)
                .fillMaxHeight(),
        ) {
            BetterAutoLiveRoadMap(
                trip = trip,
                isDark = palette.isDark,
                accentColor = palette.accent,
                surfaceColor = palette.surface,
                lineColor = palette.line,
                textColor = palette.text,
                mutedTextColor = palette.text2,
                modifier = Modifier.fillMaxSize(),
                interactive = false,
                initialZoom = 16,
                onTapNonInteractive = { onOpenTab(BetterAutoTab.MAP_TRIP) },
            )
            // Top-left frosted Clock + Date chip
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(14.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(palette.surface.copy(alpha = 0.86f))
                    .border(1.dp, palette.line, RoundedCornerShape(18.dp))
                    .clickable { onOpenTab(BetterAutoTab.MAP_TRIP) }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(
                    text = timeText,
                    style = TextStyle(
                        color = palette.text,
                        fontSize = if (compact) 32.sp else 40.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFeatureSettings = "tnum",
                    ),
                )
                Text(dateText, color = palette.text2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            // Bottom-left frosted Live Speed + Heading + Trip Distance pill
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(14.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(palette.surface.copy(alpha = 0.88f))
                    .border(1.dp, palette.line, RoundedCornerShape(18.dp))
                    .clickable { onOpenTab(BetterAutoTab.MAP_TRIP) }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        if (trip.hasFix) speedVal.toString() else "--",
                        style = TextStyle(
                            color = palette.accent,
                            fontSize = 34.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(speedUnit, color = palette.text2, fontSize = 14.sp, modifier = Modifier.padding(bottom = 5.dp))
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        if (trip.hasFix) trip.cardinalDirection() else "GPS",
                        color = palette.emerald,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        String.format(Locale.getDefault(), "%.1f %s", distVal, distUnit),
                        style = TextStyle(
                            color = palette.text2,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                }
            }
        }

        // Right column: Music widget + Notifications / Quick Action widget
        Column(
            Modifier.weight(1.15f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Now Playing Music Widget
            CockpitCard(
                palette = palette,
                modifier = Modifier.weight(1.1f).fillMaxWidth(),
                onClick = { onOpenTab(BetterAutoTab.MUSIC) },
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AlbumArtBox(palette = palette, nowPlaying = nowPlaying, size = 68.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            nowPlaying.title.ifBlank { stringResource(R.string.ba_music_idle) },
                            color = palette.text,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            nowPlaying.artist.ifBlank {
                                nowPlaying.appName.ifBlank { stringResource(R.string.ba_music_tap_play) }
                            },
                            color = palette.text2,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundActionButton(palette, CockpitGlyph.PREV, 52.dp) { BetterAutoState.mediaPrevious(context) }
                    RoundActionButton(
                        palette = palette,
                        glyph = if (nowPlaying.playing) CockpitGlyph.PAUSE else CockpitGlyph.PLAY,
                        size = 60.dp,
                        primary = true,
                    ) { BetterAutoState.mediaPlayPause(context) }
                    RoundActionButton(palette, CockpitGlyph.NEXT, 52.dp) { BetterAutoState.mediaNext(context) }
                }
            }

            // Bottom right: Latest Notification OR Quick Shortcuts
            CockpitCard(
                palette = palette,
                modifier = Modifier.weight(0.9f).fillMaxWidth(),
                onClick = { onOpenTab(BetterAutoTab.NOTIFICATIONS) },
            ) {
                val latest = notifications.firstOrNull()
                if (latest != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CockpitIcon(CockpitGlyph.BELL, palette.accent, 20.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "${latest.sender} · ${latest.appName}",
                            color = palette.text,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (privacyMode) stringResource(R.string.ba_privacy_hidden) else latest.text,
                        color = palette.text2,
                        fontSize = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Row(
                        Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuickShortcutChip(
                            palette = palette,
                            label = stringResource(R.string.ba_tab_phone),
                            modifier = Modifier.weight(1f),
                        ) { onOpenTab(BetterAutoTab.PHONE) }
                        QuickShortcutChip(
                            palette = palette,
                            label = stringResource(R.string.ba_tab_vitals),
                            modifier = Modifier.weight(1f),
                        ) { onOpenTab(BetterAutoTab.VITALS) }
                        QuickShortcutChip(
                            palette = palette,
                            label = stringResource(R.string.ba_switch_aa),
                            accent = true,
                            modifier = Modifier.weight(1f),
                        ) { onSwitchToAa() }
                    }
                }
            }
        }
    }
}

@Composable
private fun MusicCockpitTab(palette: CockpitPalette, nowPlaying: NowPlayingState) {
    val context = LocalContext.current
    val hasAccess = remember { BetterAutoState.isNotificationAccessGranted(context) }
    CockpitCard(palette = palette, modifier = Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AlbumArtBox(palette = palette, nowPlaying = nowPlaying, size = 190.dp)
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
                Text(
                    nowPlaying.appName.ifBlank { stringResource(R.string.ba_tab_music) }.uppercase(),
                    color = palette.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.4.sp,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    nowPlaying.title.ifBlank { stringResource(R.string.ba_music_idle) },
                    color = palette.text,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    listOf(nowPlaying.artist, nowPlaying.album).filter { it.isNotBlank() }.joinToString(" · ")
                        .ifBlank {
                            if (hasAccess) stringResource(R.string.ba_music_tap_play)
                            else stringResource(R.string.ba_music_grant_hint)
                        },
                    color = palette.text2,
                    fontSize = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(24.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundActionButton(palette, CockpitGlyph.VOL_DOWN, 54.dp) { BetterAutoState.adjustVolume(context, up = false) }
                    RoundActionButton(palette, CockpitGlyph.PREV, 62.dp) { BetterAutoState.mediaPrevious(context) }
                    RoundActionButton(
                        palette = palette,
                        glyph = if (nowPlaying.playing) CockpitGlyph.PAUSE else CockpitGlyph.PLAY,
                        size = 76.dp,
                        primary = true,
                    ) { BetterAutoState.mediaPlayPause(context) }
                    RoundActionButton(palette, CockpitGlyph.NEXT, 62.dp) { BetterAutoState.mediaNext(context) }
                    RoundActionButton(palette, CockpitGlyph.VOL_UP, 54.dp) { BetterAutoState.adjustVolume(context, up = true) }
                }
            }
        }
    }
}

@Composable
private fun MapTripCockpitTab(
    palette: CockpitPalette,
    trip: TripGpsState,
    useMph: Boolean,
    onResetTrip: () -> Unit,
    onSwitchToAa: () -> Unit,
) {
    val context = LocalContext.current
    val companionInstalled = remember { BetterAutoCompanion.inspect(context).installed }
    val unit = if (useMph) "mph" else "km/h"
    val distUnit = if (useMph) "mi" else "km"
    val speed = if (useMph) (trip.speedKmh * 0.621371f).roundToInt() else trip.speedKmh.roundToInt()
    val avg = if (useMph) (trip.avgSpeedKmh * 0.621371f).roundToInt() else trip.avgSpeedKmh.roundToInt()
    val max = if (useMph) (trip.maxSpeedKmh * 0.621371f).roundToInt() else trip.maxSpeedKmh.roundToInt()
    val dist = if (useMph) trip.distanceMeters / 1609.344 else trip.distanceMeters / 1000.0
    val mins = trip.elapsedSec / 60L
    val secs = trip.elapsedSec % 60L

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // Left 62%: Full interactive Live GPS Road Map with Zoom, Pan, Heading-Up & Speed badge!
        Box(Modifier.weight(1.55f).fillMaxHeight()) {
            BetterAutoLiveRoadMap(
                trip = trip,
                isDark = palette.isDark,
                accentColor = palette.accent,
                surfaceColor = palette.surface,
                lineColor = palette.line,
                textColor = palette.text,
                mutedTextColor = palette.text2,
                modifier = Modifier.fillMaxSize(),
                interactive = true,
                initialZoom = 16,
            )
            // Floating live Speed + Heading pill (bottom-left)
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface.copy(alpha = 0.88f))
                    .border(1.dp, palette.line, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (trip.hasFix) speed.toString() else "--",
                    style = TextStyle(
                        color = palette.accent,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFeatureSettings = "tnum",
                    ),
                )
                Text(unit, color = palette.text2, fontSize = 14.sp, modifier = Modifier.padding(bottom = 5.dp))
                Text(
                    if (trip.hasFix) trip.cardinalDirection() else "GPS",
                    color = palette.emerald,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
        }

        // Right 38%: Trip stats + Turn-by-Turn Navigation Launchers
        Column(Modifier.weight(1.0f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CockpitCard(palette = palette, modifier = Modifier.weight(1f).fillMaxWidth()) {
                Text(stringResource(R.string.ba_trip_title), color = palette.text, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TripMetric(palette, stringResource(R.string.ba_trip_distance), String.format(Locale.getDefault(), "%.1f %s", dist, distUnit))
                    TripMetric(palette, stringResource(R.string.ba_trip_time), String.format(Locale.getDefault(), "%02d:%02d", mins, secs))
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TripMetric(palette, stringResource(R.string.ba_trip_avg), "$avg $unit")
                    TripMetric(palette, stringResource(R.string.ba_trip_max), "$max $unit")
                }
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuickShortcutChip(palette, stringResource(R.string.ba_trip_reset)) { onResetTrip() }
                    QuickShortcutChip(palette, stringResource(R.string.ba_open_maps_aa), accent = true) { onSwitchToAa() }
                }
            }

            CockpitCard(palette = palette, modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QuickShortcutChip(palette, "Google Maps", Modifier.weight(1f)) {
                        if (!BetterAutoState.launchNavApp(context, "com.google.android.apps.maps")) {
                            BetterAutoState.showBanner("Google Maps not installed")
                        }
                    }
                    QuickShortcutChip(palette, "Waze", Modifier.weight(1f)) {
                        if (!BetterAutoState.launchNavApp(context, "com.waze")) {
                            BetterAutoState.showBanner("Waze not installed")
                        }
                    }
                    if (companionInstalled) {
                        QuickShortcutChip(palette, "BetterAuto", Modifier.weight(1f), accent = true) {
                            BetterAutoCompanion.launchApp(context)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TripMetric(palette: CockpitPalette, label: String, value: String) {
    Column {
        Text(label, color = palette.text2, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        Text(
            value,
            style = TextStyle(
                color = palette.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

@Composable
private fun PhoneCockpitTab(palette: CockpitPalette, compact: Boolean) {
    val context = LocalContext.current
    var digits by remember { mutableStateOf("") }
    val favorites = remember { BetterAutoState.loadFavorites(context) }

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // Favorite quick-dial contacts
        CockpitCard(palette = palette, modifier = Modifier.weight(0.95f).fillMaxHeight()) {
            Text(stringResource(R.string.ba_phone_favorites), color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
            Spacer(Modifier.height(10.dp))
            if (favorites.isEmpty()) {
                Text(stringResource(R.string.ba_phone_no_favorites), color = palette.text2, fontSize = 15.sp)
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(favorites) { fav ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(palette.surface2)
                                .border(1.dp, palette.line, RoundedCornerShape(16.dp))
                                .clickable {
                                    BetterAutoState.dialNumber(context, fav.number)
                                    BetterAutoState.showBanner("Calling ${fav.name}")
                                }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CockpitIcon(CockpitGlyph.PHONE, palette.emerald, 20.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(fav.name, color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                                Text(fav.number, color = palette.text2, fontSize = 14.sp)
                            }
                        }
                    }
                }
            }
        }

        // Road-safe Keypad
        CockpitCard(palette = palette, modifier = Modifier.weight(1.1f).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    digits.ifEmpty { stringResource(R.string.ba_phone_enter_number) },
                    style = TextStyle(
                        color = if (digits.isEmpty()) palette.text2 else palette.text,
                        fontSize = if (compact) 20.sp else 24.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFeatureSettings = "tnum",
                    ),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                if (digits.isNotEmpty()) {
                    QuickShortcutChip(palette, "⌫") { digits = digits.dropLast(1) }
                }
            }
            Spacer(Modifier.height(8.dp))
            val rows = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("*", "0", "#"),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (r in rows) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (k in r) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(palette.surface2)
                                    .border(1.dp, palette.line, RoundedCornerShape(14.dp))
                                    .clickable { if (digits.length < 18) digits += k },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(k, color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .clip(RoundedCornerShape(25.dp))
                    .background(if (digits.isNotEmpty()) palette.emerald else palette.surface2)
                    .clickable(enabled = digits.isNotEmpty()) {
                        BetterAutoState.dialNumber(context, digits)
                        BetterAutoState.showBanner("Dialing $digits")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.ba_phone_call),
                    color = if (digits.isNotEmpty()) Color.White else palette.text2,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
            }
        }
    }
}

@Composable
private fun NotificationsCockpitTab(
    palette: CockpitPalette,
    notifications: List<CarNotifItem>,
    privacyMode: Boolean,
    quietMode: Boolean,
    onTogglePrivacy: () -> Unit,
    onToggleQuiet: () -> Unit,
) {
    val context = LocalContext.current
    val replies = remember { BetterAutoState.loadQuickReplies(context) }
    val granted = remember { BetterAutoState.isNotificationAccessGranted(context) }

    CockpitCard(palette = palette, modifier = Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.ba_tab_notifications), color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
            Spacer(Modifier.weight(1f))
            QuickShortcutChip(
                palette = palette,
                label = if (privacyMode) stringResource(R.string.ba_privacy_on) else stringResource(R.string.ba_privacy_off),
                accent = privacyMode,
            ) { onTogglePrivacy() }
            Spacer(Modifier.width(8.dp))
            QuickShortcutChip(
                palette = palette,
                label = if (quietMode) stringResource(R.string.ba_quiet_on) else stringResource(R.string.ba_quiet_off),
                accent = quietMode,
            ) { onToggleQuiet() }
        }
        Spacer(Modifier.height(12.dp))
        when {
            !granted -> {
                Text(stringResource(R.string.ba_notif_needs_access), color = palette.text2, fontSize = 17.sp)
            }
            notifications.isEmpty() -> {
                Text(stringResource(R.string.ba_notif_empty), color = palette.text2, fontSize = 17.sp)
            }
            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(notifications, key = { it.key }) { item ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(palette.surface2)
                                .border(1.dp, palette.line, RoundedCornerShape(18.dp))
                                .padding(14.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(item.sender, color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                                Text(item.appName, color = palette.accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (privacyMode) stringResource(R.string.ba_privacy_hidden) else item.text,
                                color = palette.text2,
                                fontSize = 16.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.canReply && !privacyMode) {
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (r in replies.take(3)) {
                                        QuickShortcutChip(palette, r) {
                                            BetterAutoState.sendQuickReply(context, item, r)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VitalsCockpitTab(
    palette: CockpitPalette,
    liveStats: String,
    battery: PhoneBatteryState,
    obd: ObdManager.ObdSnapshot,
    audio: ShizukuAudioRouter.AudioRouterState,
    carName: String,
    linkName: String,
    useMph: Boolean,
    onToggleUnits: () -> Unit,
    onScanDtcs: () -> Unit,
    onSwitchToAa: () -> Unit,
) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // Left: Live OBD-II Vehicle Telemetry
        CockpitCard(palette = palette, modifier = Modifier.weight(1.1f).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.obd_screen_title), color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        if (obd.isLive) obd.deviceName else stringResource(R.string.obd_cockpit_standby),
                        color = if (obd.isLive) palette.emerald else palette.text2,
                        fontSize = 14.sp,
                    )
                }
                if (obd.isLive) {
                    QuickShortcutChip(palette, stringResource(R.string.obd_scan_dtcs_btn), accent = obd.milOn) {
                        onScanDtcs()
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ObdCockpitMiniTile(
                    palette,
                    stringResource(R.string.obd_gauge_rpm),
                    obd.rpm?.toString() ?: "--",
                    if ((obd.rpm ?: 0) >= 5000) palette.amber else palette.accent,
                    Modifier.weight(1f),
                )
                ObdCockpitMiniTile(
                    palette,
                    stringResource(R.string.obd_gauge_coolant),
                    obd.coolantC?.let { "${it}°C" } ?: "--",
                    if ((obd.coolantC ?: 0) >= 105) palette.amber else palette.emerald,
                    Modifier.weight(1f),
                )
                ObdCockpitMiniTile(
                    palette,
                    stringResource(R.string.obd_gauge_boost),
                    obd.boostPsi?.let { String.format(Locale.US, "%+.1f psi", it) } ?: "--",
                    palette.text,
                    Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ObdCockpitMiniTile(
                    palette,
                    stringResource(R.string.obd_gauge_voltage),
                    obd.batteryVolts?.let { String.format(Locale.US, "%.1fV", it) } ?: "--",
                    if ((obd.batteryVolts ?: 14.0) < 12.0) palette.amber else palette.emerald,
                    Modifier.weight(1f),
                )
                ObdCockpitMiniTile(
                    palette,
                    stringResource(R.string.obd_gauge_fuel_trim),
                    obd.stftPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--",
                    palette.text,
                    Modifier.weight(1f),
                )
                ObdCockpitMiniTile(
                    palette,
                    "DTCs",
                    if (obd.isLive) (obd.storedDtcs.size + obd.pendingDtcs.size).toString() else "--",
                    if (obd.milOn || obd.storedDtcs.isNotEmpty()) palette.amber else palette.emerald,
                    Modifier.weight(1f),
                )
            }
        }

        // Right: Bridge, Lossless Audio Router & Phone Vitals
        CockpitCard(palette = palette, modifier = Modifier.weight(1.0f).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ba_vitals_title), color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                    Text(carName, color = palette.text2, fontSize = 14.sp)
                }
                QuickShortcutChip(palette, if (useMph) "mph" else "km/h") { onToggleUnits() }
                Spacer(Modifier.width(8.dp))
                QuickShortcutChip(palette, stringResource(R.string.ba_switch_aa), accent = true) { onSwitchToAa() }
            }
            Spacer(Modifier.height(10.dp))
            VitalsRow(palette, stringResource(R.string.ba_vitals_link), linkName)
            VitalsRow(palette, stringResource(R.string.ba_vitals_stream), liveStats.ifBlank { "60 FPS Direct Cockpit" })
            VitalsRow(
                palette,
                stringResource(R.string.audio_router_vitals_label),
                if (audio.active) "48 kHz PCM -> ${audio.outputDeviceName}" else audio.statusText,
            )
            VitalsRow(
                palette,
                stringResource(R.string.ba_vitals_battery),
                if (battery.percent >= 0) {
                    "${battery.percent}% · ${String.format(Locale.getDefault(), "%.1f°C", battery.tempC)}" +
                        if (battery.charging) " ⚡" else ""
                } else {
                    "--"
                },
            )
        }
    }
}

@Composable
private fun ObdCockpitMiniTile(
    palette: CockpitPalette,
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surface2)
            .border(1.dp, palette.line, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(label, color = palette.text2, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        Text(
            value,
            style = TextStyle(
                color = valueColor,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun VitalsRow(palette: CockpitPalette, label: String, value: String) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = palette.text2, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(
                value,
                style = TextStyle(
                    color = palette.text,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(palette.line))
    }
}

@Composable
private fun CockpitCard(
    palette: CockpitPalette,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier
            .clip(shape)
            .background(palette.surface)
            .border(1.dp, palette.line, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(18.dp),
    ) {
        content()
    }
}

@Composable
private fun AlbumArtBox(palette: CockpitPalette, nowPlaying: NowPlayingState, size: Dp) {
    val shape = RoundedCornerShape(20.dp)
    val bmp = nowPlaying.artwork
    Box(
        Modifier
            .size(size)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(palette.accent.copy(alpha = 0.35f), palette.surface2),
                ),
            )
            .border(1.dp, palette.line, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null && !bmp.isRecycled) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CockpitIcon(CockpitGlyph.MUSIC, palette.accent, size * 0.42f)
        }
    }
}

@Composable
private fun RoundActionButton(
    palette: CockpitPalette,
    glyph: CockpitGlyph,
    size: Dp,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (primary) palette.accent else palette.surface2)
            .border(1.dp, if (primary) palette.accent else palette.line, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        CockpitIcon(
            glyph = glyph,
            tint = if (primary) Color.White else palette.text,
            size = size * 0.46f,
        )
    }
}

@Composable
private fun QuickShortcutChip(
    palette: CockpitPalette,
    label: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (accent) palette.accent.copy(alpha = 0.2f) else palette.surface2)
            .border(1.dp, if (accent) palette.accent else palette.line, RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (accent) palette.accent else palette.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Crisp zero-dependency vector glyphs drawn on Canvas (24dp automotive stroke language). */
@Composable
private fun CockpitIcon(glyph: CockpitGlyph, tint: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (glyph) {
            CockpitGlyph.HOME -> {
                val p = Path().apply {
                    moveTo(w * 0.15f, h * 0.48f)
                    lineTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.85f, h * 0.48f)
                    moveTo(w * 0.24f, h * 0.44f)
                    lineTo(w * 0.24f, h * 0.84f)
                    lineTo(w * 0.76f, h * 0.84f)
                    lineTo(w * 0.76f, h * 0.44f)
                }
                drawPath(p, tint, style = stroke)
            }
            CockpitGlyph.MUSIC -> {
                val p = Path().apply {
                    moveTo(w * 0.36f, h * 0.72f)
                    lineTo(w * 0.36f, h * 0.24f)
                    lineTo(w * 0.78f, h * 0.16f)
                    lineTo(w * 0.78f, h * 0.64f)
                }
                drawPath(p, tint, style = stroke)
                drawCircle(tint, w * 0.11f, Offset(w * 0.28f, h * 0.74f))
                drawCircle(tint, w * 0.11f, Offset(w * 0.70f, h * 0.66f))
            }
            CockpitGlyph.COMPASS -> {
                drawCircle(tint, w * 0.36f, Offset(w * 0.5f, h * 0.5f), style = stroke)
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.26f)
                    lineTo(w * 0.62f, h * 0.64f)
                    lineTo(w * 0.50f, h * 0.55f)
                    lineTo(w * 0.38f, h * 0.64f)
                    close()
                }
                drawPath(p, tint)
            }
            CockpitGlyph.PHONE -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.22f)
                    lineTo(w * 0.38f, h * 0.36f)
                    lineTo(w * 0.32f, h * 0.46f)
                    quadraticBezierTo(w * 0.44f, h * 0.60f, w * 0.54f, h * 0.68f)
                    lineTo(w * 0.64f, h * 0.62f)
                    lineTo(w * 0.78f, h * 0.74f)
                    lineTo(w * 0.70f, h * 0.84f)
                    quadraticBezierTo(w * 0.30f, h * 0.82f, w * 0.16f, h * 0.32f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }
            CockpitGlyph.BELL -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.70f)
                    lineTo(w * 0.78f, h * 0.70f)
                    moveTo(w * 0.30f, h * 0.70f)
                    lineTo(w * 0.30f, h * 0.44f)
                    quadraticBezierTo(w * 0.30f, h * 0.20f, w * 0.50f, h * 0.20f)
                    quadraticBezierTo(w * 0.70f, h * 0.20f, w * 0.70f, h * 0.44f)
                    lineTo(w * 0.70f, h * 0.70f)
                }
                drawPath(p, tint, style = stroke)
                drawCircle(tint, w * 0.07f, Offset(w * 0.50f, h * 0.82f))
            }
            CockpitGlyph.GAUGE -> {
                drawArc(
                    color = tint,
                    startAngle = 140f,
                    sweepAngle = 260f,
                    useCenter = false,
                    topLeft = Offset(w * 0.14f, h * 0.16f),
                    size = Size(w * 0.72f, h * 0.72f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.54f), Offset(w * 0.68f, h * 0.34f), strokeWidth = w * 0.095f, cap = StrokeCap.Round)
            }
            CockpitGlyph.PLAY -> {
                val p = Path().apply {
                    moveTo(w * 0.30f, h * 0.20f)
                    lineTo(w * 0.82f, h * 0.50f)
                    lineTo(w * 0.30f, h * 0.80f)
                    close()
                }
                drawPath(p, tint)
            }
            CockpitGlyph.PAUSE -> {
                drawLine(tint, Offset(w * 0.34f, h * 0.22f), Offset(w * 0.34f, h * 0.78f), strokeWidth = w * 0.16f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.66f, h * 0.22f), Offset(w * 0.66f, h * 0.78f), strokeWidth = w * 0.16f, cap = StrokeCap.Round)
            }
            CockpitGlyph.PREV -> {
                drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), strokeWidth = w * 0.11f, cap = StrokeCap.Round)
                val p = Path().apply {
                    moveTo(w * 0.76f, h * 0.24f)
                    lineTo(w * 0.34f, h * 0.50f)
                    lineTo(w * 0.76f, h * 0.76f)
                    close()
                }
                drawPath(p, tint)
            }
            CockpitGlyph.NEXT -> {
                drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), strokeWidth = w * 0.11f, cap = StrokeCap.Round)
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.24f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.24f, h * 0.76f)
                    close()
                }
                drawPath(p, tint)
            }
            CockpitGlyph.VOL_UP -> {
                drawLine(tint, Offset(w * 0.22f, h * 0.50f), Offset(w * 0.78f, h * 0.50f), strokeWidth = w * 0.11f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.22f), Offset(w * 0.50f, h * 0.78f), strokeWidth = w * 0.11f, cap = StrokeCap.Round)
            }
            CockpitGlyph.VOL_DOWN -> {
                drawLine(tint, Offset(w * 0.22f, h * 0.50f), Offset(w * 0.78f, h * 0.50f), strokeWidth = w * 0.11f, cap = StrokeCap.Round)
            }
            CockpitGlyph.MOON -> {
                val p = Path().apply {
                    moveTo(w * 0.64f, h * 0.18f)
                    cubicTo(w * 0.34f, h * 0.22f, w * 0.22f, h * 0.52f, w * 0.40f, h * 0.74f)
                    cubicTo(w * 0.54f, h * 0.88f, w * 0.76f, h * 0.82f, w * 0.82f, h * 0.66f)
                    cubicTo(w * 0.60f, h * 0.68f, w * 0.48f, h * 0.46f, w * 0.64f, h * 0.18f)
                }
                drawPath(p, tint, style = stroke)
            }
            CockpitGlyph.SUN -> {
                drawCircle(tint, w * 0.20f, Offset(w * 0.50f, h * 0.50f), style = stroke)
                for (i in 0 until 8) {
                    val a = i * PI / 4.0
                    val sx = w * 0.50f + (w * 0.30f) * cos(a).toFloat()
                    val sy = h * 0.50f + (h * 0.30f) * sin(a).toFloat()
                    val ex = w * 0.50f + (w * 0.42f) * cos(a).toFloat()
                    val ey = h * 0.50f + (h * 0.42f) * sin(a).toFloat()
                    drawLine(tint, Offset(sx, sy), Offset(ex, ey), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                }
            }
            CockpitGlyph.EYE_OFF -> {
                drawLine(tint, Offset(w * 0.18f, h * 0.20f), Offset(w * 0.82f, h * 0.80f), strokeWidth = w * 0.10f, cap = StrokeCap.Round)
                drawArc(
                    color = tint,
                    startAngle = 200f,
                    sweepAngle = 140f,
                    useCenter = false,
                    topLeft = Offset(w * 0.14f, h * 0.28f),
                    size = Size(w * 0.72f, h * 0.44f),
                    style = stroke,
                )
            }
            CockpitGlyph.SWITCH_AA -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.82f, h * 0.82f)
                    lineTo(w * 0.50f, h * 0.68f)
                    lineTo(w * 0.18f, h * 0.82f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }
        }
    }
}
