package dev.caraalink.betterauto

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.input.pointer.pointerInput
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
import dev.caraalink.service.PowerSaveGuard
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    HOME, MUSIC, COMPASS, YOUTUBE, PHONE, BELL, GAUGE,
    PLAY, PAUSE, PREV, NEXT, VOL_UP, VOL_DOWN,
    MOON, SUN, EYE_OFF, SWITCH_AA, MIC,
}

private enum class HomeSecondaryWidget { AUTO, CALENDAR, FAVORITES, YOUTUBE }

private enum class PhoneSubTab { FAVORITES, RECENTS, CONTACTS, KEYPAD }

/**
 * Full-screen responsive Car Cockpit UI inspired by Simone Luconi's BetterAuto (GPL-3.0).
 *
 * Feature parity & extensions:
 * - Live GPS Road Map + Valhalla/OSRM Turn-by-Turn Navigation + Photon Place Search + TTS Voice Prompts
 * - Built-in YouTube Car Theater Player (search keyboard, fullscreen video, background audio while navigating)
 * - Dynamic Album-Art Tinted Music Player with interactive seek bar & multi-app switcher
 * - Live Outside Weather (Open-Meteo) + Calendar Agenda + Customizable Home widgets
 * - Full Phone (Favorites, Recents Call Log, Contacts with A-Z jump, Keypad, Active Call mute)
 * - Grouped Notifications with Heads-Up Banner, App Filter, TTS Read-Aloud, Voice Dictation & Quick Replies
 * - In-Car Voice Assistant (Navigation, YouTube, Calls, Media, Tabs, Messages)
 * - Live ELM327 OBD-II Gauges + Plain-English Fault Code Diagnostics & Clear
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
    val mediaSessions by BetterAutoState.mediaSessions.collectAsState()
    val notifications by BetterAutoState.notifications.collectAsState()
    val incomingPopup by BetterAutoState.incomingPopup.collectAsState()
    val trip by BetterAutoState.trip.collectAsState()
    val navState by BetterAutoNavigator.state.collectAsState()
    val weather by BetterAutoWeatherCalendar.weather.collectAsState()
    val calendarEvents by BetterAutoWeatherCalendar.events.collectAsState()
    val ytStatus by BetterAutoYouTubeState.status.collectAsState()
    val ytPendingCmd by BetterAutoYouTubeState.pendingCommand.collectAsState()
    val voiceState by BetterAutoVoiceAssistant.uiState.collectAsState()
    val nightOverride by BetterAutoState.nightOverride.collectAsState()
    val privacyMode by BetterAutoState.privacyMode.collectAsState()
    val quietMode by BetterAutoState.quietMode.collectAsState()
    val banner by BetterAutoState.statusBanner.collectAsState()
    val dayNightState by DayNightController.state.collectAsState()
    val obdState by ObdManager.snapshot.collectAsState()
    val audioState by ShizukuAudioRouter.state.collectAsState()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var elapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var liveStats by remember { mutableStateOf(PerfStats.summary()) }
    var battery by remember { mutableStateOf(BetterAutoState.readPhoneBattery(context)) }
    var powerSaveOn by remember { mutableStateOf(PowerSaveGuard.isPowerSaveActive(context)) }
    var connSnap by remember { mutableStateOf(ConnectionStateHolder.snapshot) }
    var useMph by remember { mutableStateOf(AppSettings.betterAutoUseMph(context)) }
    var homeWidget by remember { mutableStateOf(HomeSecondaryWidget.AUTO) }
    var youtubeMounted by remember { mutableStateOf(false) }

    LaunchedEffect(activeTab, ytPendingCmd) {
        if (activeTab == BetterAutoTab.YOUTUBE || ytPendingCmd != null) {
            youtubeMounted = true
        }
    }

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
            BetterAutoVoiceAssistant.dismiss()
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            elapsedMs = SystemClock.elapsedRealtime()
            liveStats = PerfStats.summary()
            battery = BetterAutoState.readPhoneBattery(context)
            powerSaveOn = PowerSaveGuard.isPowerSaveActive(context)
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
    val ytFullscreen = activeTab == BetterAutoTab.YOUTUBE && ytStatus.fullscreen

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(p.bg),
    ) {
        val compact = maxWidth < 740.dp
        Row(Modifier.fillMaxSize()) {
            // Left App Rail (hidden cleanly during YouTube Theater Fullscreen)
            if (!ytFullscreen) {
                CockpitRail(
                    palette = p,
                    activeTab = activeTab,
                    unreadCount = if (quietMode) 0 else notifications.size,
                    ytPlaying = ytStatus.playing,
                    compact = compact,
                    onSelect = { BetterAutoState.selectTab(it) },
                )
            }

            // Right main column: Status bar + Active screen
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (!ytFullscreen) {
                    CockpitStatusBar(
                        palette = p,
                        timeText = timeText,
                        weatherText = if (weather.available) weather.formattedTemp(useMph) else null,
                        speedText = if (trip.hasFix) "$speedValue $speedUnit" else null,
                        nowPlaying = nowPlaying,
                        ytStatus = ytStatus,
                        activeTab = activeTab,
                        linkLabel = when {
                            previewMode -> stringResource(R.string.ba_preview_tag)
                            connSnap.link == CarLink.CABLE -> stringResource(R.string.link_cable_short)
                            connSnap.link == CarLink.WIRELESS -> stringResource(R.string.link_wireless_short)
                            else -> "AutoForge"
                        },
                        batteryPct = battery.percent,
                        isDark = isDark,
                        privacyMode = privacyMode,
                        onOpenMusic = { BetterAutoState.selectTab(BetterAutoTab.MUSIC) },
                        onOpenYouTube = { BetterAutoState.selectTab(BetterAutoTab.YOUTUBE) },
                        onStartVoice = { BetterAutoVoiceAssistant.startListening(context) },
                        onToggleTheme = { BetterAutoState.toggleNightOverride(isDark) },
                        onSwitchToAa = if (previewMode && onExitPreview != null) onExitPreview else onSwitchToAndroidAuto,
                        switchLabel = if (previewMode) stringResource(R.string.ba_close_preview) else stringResource(R.string.ba_switch_aa),
                    )
                }

                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (ytFullscreen) 0.dp else 14.dp,
                            vertical = if (ytFullscreen) 0.dp else 10.dp,
                        ),
                ) {
                    // Persistent YouTube Layer: lazy-mounted on first use (0 RAM/CPU overhead when
                    // driving without YouTube), then stays mounted for background audio while viewing Map/Home!
                    if (youtubeMounted) {
                        BetterAutoYouTubeLayer(
                            visible = activeTab == BetterAutoTab.YOUTUBE,
                            isDark = p.isDark,
                            accentColor = p.accent,
                            surfaceColor = p.surface,
                            surface2Color = p.surface2,
                            lineColor = p.line,
                            textColor = p.text,
                            mutedTextColor = p.text2,
                            onRequestVoiceYouTube = { BetterAutoVoiceAssistant.startListening(context) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    if (activeTab != BetterAutoTab.YOUTUBE) {
                        when (activeTab) {
                            BetterAutoTab.HOME -> HomeCockpitTab(
                                palette = p,
                                compact = compact,
                                timeText = timeText,
                                dateText = dateText,
                                weather = weather,
                                trip = trip,
                                navState = navState,
                                useMph = useMph,
                                nowPlaying = nowPlaying,
                                elapsedMs = elapsedMs,
                                notifications = notifications,
                                calendarEvents = calendarEvents,
                                ytStatus = ytStatus,
                                privacyMode = privacyMode,
                                secondaryWidget = homeWidget,
                                onSelectSecondaryWidget = { homeWidget = it },
                                onOpenTab = { BetterAutoState.selectTab(it) },
                                onSwitchToAa = onSwitchToAndroidAuto,
                            )
                            BetterAutoTab.MUSIC -> MusicCockpitTab(
                                palette = p,
                                nowPlaying = nowPlaying,
                                mediaSessions = mediaSessions,
                                elapsedMs = elapsedMs,
                            )
                            BetterAutoTab.MAP_TRIP -> MapTripCockpitTab(
                                palette = p,
                                trip = trip,
                                navState = navState,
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
                                powerSaveOn = powerSaveOn,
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
                                onClearDtcs = {
                                    ObdManager.requestClearDtcs { ok ->
                                        BetterAutoState.showBanner(
                                            if (ok) "OBD-II fault codes cleared" else "Clear DTCs failed — ignition ON, engine OFF",
                                        )
                                    }
                                },
                                onSwitchToAa = onSwitchToAndroidAuto,
                            )
                            BetterAutoTab.YOUTUBE -> Unit
                        }
                    }

                    // Incoming Notification Heads-Up Banner (upstream BetterAuto style)
                    incomingPopup?.let { item ->
                        IncomingNotificationBanner(
                            palette = p,
                            item = item,
                            privacyMode = privacyMode,
                            onReadAloud = { BetterAutoState.readNotificationAloud(context, item) },
                            onOpen = {
                                BetterAutoState.dismissIncomingPopup()
                                BetterAutoState.selectTab(BetterAutoTab.NOTIFICATIONS)
                            },
                            onDismiss = { BetterAutoState.dismissIncomingPopup() },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 6.dp),
                        )
                    }

                    // Voice Assistant Listening Overlay
                    if (voiceState.visible) {
                        VoiceAssistantOverlay(
                            palette = p,
                            state = voiceState,
                            onCancel = { BetterAutoVoiceAssistant.dismiss() },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    // Transient status toast pill
                    banner?.let { msg ->
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 8.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(p.accent)
                                .padding(horizontal = 22.dp, vertical = 10.dp),
                        ) {
                            Text(msg, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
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
    ytPlaying: Boolean,
    compact: Boolean,
    onSelect: (BetterAutoTab) -> Unit,
) {
    val railWidth = if (compact) 70.dp else 82.dp
    val tabs = listOf(
        BetterAutoTab.HOME to CockpitGlyph.HOME,
        BetterAutoTab.MUSIC to CockpitGlyph.MUSIC,
        BetterAutoTab.MAP_TRIP to CockpitGlyph.COMPASS,
        BetterAutoTab.YOUTUBE to CockpitGlyph.YOUTUBE,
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
                    .size(if (compact) 48.dp else 56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (selected) palette.accent.copy(alpha = 0.22f) else Color.Transparent)
                    .border(
                        width = if (selected) 2.dp else 0.dp,
                        color = if (selected) palette.accent else Color.Transparent,
                        shape = RoundedCornerShape(16.dp),
                    )
                    .clickable { onSelect(tab) },
                contentAlignment = Alignment.Center,
            ) {
                CockpitIcon(
                    glyph = glyph,
                    tint = if (selected) palette.accent else palette.text2,
                    size = 25.dp,
                )
                if (tab == BetterAutoTab.NOTIFICATIONS && unreadCount > 0) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .size(17.dp)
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
                if (tab == BetterAutoTab.YOUTUBE && ytPlaying && !selected) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFEF4444)),
                    )
                }
            }
        }
    }
}

@Composable
private fun CockpitStatusBar(
    palette: CockpitPalette,
    timeText: String,
    weatherText: String?,
    speedText: String?,
    nowPlaying: NowPlayingState,
    ytStatus: YouTubeLiveStatus,
    activeTab: BetterAutoTab,
    linkLabel: String,
    batteryPct: Int,
    isDark: Boolean,
    privacyMode: Boolean,
    onOpenMusic: () -> Unit,
    onOpenYouTube: () -> Unit,
    onStartVoice: () -> Unit,
    onToggleTheme: () -> Unit,
    onSwitchToAa: () -> Unit,
    switchLabel: String,
) {
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .height(54.dp)
            .background(palette.rail.copy(alpha = 0.88f))
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = timeText,
            style = TextStyle(
                color = palette.text,
                fontSize = 21.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFeatureSettings = "tnum",
            ),
        )
        if (weatherText != null) {
            Spacer(Modifier.width(10.dp))
            StatusPill(text = weatherText, accent = palette.amber)
        }
        Spacer(Modifier.width(8.dp))
        StatusPill(text = linkLabel, accent = palette.emerald)
        if (speedText != null) {
            Spacer(Modifier.width(8.dp))
            StatusPill(text = speedText, accent = palette.accent)
        }
        if (privacyMode) {
            Spacer(Modifier.width(6.dp))
            CockpitIcon(CockpitGlyph.EYE_OFF, palette.amber, 18.dp)
        }

        // Persistent Now-Playing / Background YouTube pill in status bar (upstream BetterAuto signature!)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            when {
                ytStatus.playing && activeTab != BetterAutoTab.YOUTUBE -> {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFFEF4444).copy(alpha = 0.16f))
                            .border(1.dp, Color(0xFFEF4444).copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                            .clickable(onClick = onOpenYouTube)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("▶ YT", color = Color(0xFFEF4444), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            ytStatus.title.removeSuffix(" - YouTube"),
                            color = palette.text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "❚❚",
                            color = Color(0xFFEF4444),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier.clickable {
                                BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.TOGGLE_PLAY)
                            },
                        )
                    }
                }
                nowPlaying.hasSession && nowPlaying.title.isNotBlank() && activeTab != BetterAutoTab.MUSIC -> {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(palette.surface2)
                            .border(1.dp, palette.line, RoundedCornerShape(16.dp))
                            .clickable(onClick = onOpenMusic)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (nowPlaying.playing) "♫" else "❚❚",
                            color = palette.accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            nowPlaying.title,
                            color = palette.text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (nowPlaying.playing) "❚❚" else "▶",
                            color = palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier.clickable { BetterAutoState.mediaPlayPause(context) },
                        )
                    }
                }
            }
        }

        if (batteryPct in 0..100) {
            Text(
                "$batteryPct%",
                style = TextStyle(
                    color = palette.text2,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
            )
            Spacer(Modifier.width(8.dp))
        }
        // Voice Assistant button
        Box(
            Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(palette.accent.copy(alpha = 0.16f))
                .border(1.dp, palette.accent.copy(alpha = 0.55f), CircleShape)
                .clickable(onClick = onStartVoice),
            contentAlignment = Alignment.Center,
        ) {
            CockpitIcon(CockpitGlyph.MIC, palette.accent, 18.dp)
        }
        Spacer(Modifier.width(8.dp))
        // Day/Night toggle button
        Box(
            Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(palette.surface2)
                .border(1.dp, palette.line, CircleShape)
                .clickable(onClick = onToggleTheme),
            contentAlignment = Alignment.Center,
        ) {
            CockpitIcon(
                glyph = if (isDark) CockpitGlyph.SUN else CockpitGlyph.MOON,
                tint = palette.amber,
                size = 18.dp,
            )
        }
        Spacer(Modifier.width(8.dp))
        // Instant Switch to Android Auto pill
        Row(
            Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(palette.accent.copy(alpha = 0.18f))
                .border(1.dp, palette.accent.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
                .clickable(onClick = onSwitchToAa)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CockpitIcon(CockpitGlyph.SWITCH_AA, palette.accent, 16.dp)
            Spacer(Modifier.width(5.dp))
            Text(switchLabel, color = palette.accent, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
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
            .padding(horizontal = 9.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            style = TextStyle(
                color = accent,
                fontSize = 12.sp,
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
    weather: CarWeatherState,
    trip: TripGpsState,
    navState: NavProgressState,
    useMph: Boolean,
    nowPlaying: NowPlayingState,
    elapsedMs: Long,
    notifications: List<CarNotifItem>,
    calendarEvents: List<CarCalendarEvent>,
    ytStatus: YouTubeLiveStatus,
    privacyMode: Boolean,
    secondaryWidget: HomeSecondaryWidget,
    onSelectSecondaryWidget: (HomeSecondaryWidget) -> Unit,
    onOpenTab: (BetterAutoTab) -> Unit,
    onSwitchToAa: () -> Unit,
) {
    val context = LocalContext.current
    val speedVal = if (useMph) (trip.speedKmh * 0.621371f).roundToInt() else trip.speedKmh.roundToInt()
    val speedUnit = if (useMph) "mph" else "km/h"
    val distVal = if (useMph) trip.distanceMeters / 1609.344 else trip.distanceMeters / 1000.0
    val distUnit = if (useMph) "mi" else "km"
    val albumTint = remember(nowPlaying.accentArgb) {
        nowPlaying.accentArgb?.let { Color(it) } ?: palette.accent
    }

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // Left big tile: Live Road Map with floating Clock+Weather, Next-Turn HUD (if navigating), and Speed pill!
        Box(
            Modifier
                .weight(1.12f)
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
                activeRoute = navState.route,
                onTapNonInteractive = { onOpenTab(BetterAutoTab.MAP_TRIP) },
            )
            // Top-left: Active Turn-by-Turn Mini Banner OR Clock + Weather chip
            if (navState.active && navState.currentManeuver != null) {
                val man = navState.nextManeuver ?: navState.currentManeuver!!
                Row(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xE60C4A6E))
                        .border(1.5.dp, Color(0xFF38BDF8), RoundedCornerShape(18.dp))
                        .clickable { onOpenTab(BetterAutoTab.MAP_TRIP) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(maneuverArrow(man.kind), color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            BetterAutoNavMath.formatDistance(navState.distanceToTurnMeters, useMph),
                            color = Color(0xFF7DD3FC),
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Text(
                            man.streetName.ifBlank { man.instruction },
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Column(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(12.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(palette.surface.copy(alpha = 0.88f))
                        .border(1.dp, palette.line, RoundedCornerShape(18.dp))
                        .clickable { onOpenTab(BetterAutoTab.MAP_TRIP) }
                        .padding(horizontal = 15.dp, vertical = 9.dp),
                ) {
                    Text(
                        text = timeText,
                        style = TextStyle(
                            color = palette.text,
                            fontSize = if (compact) 30.sp else 38.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Text(
                        if (weather.available) {
                            "$dateText · ${weather.formattedTemp(useMph)} ${weather.conditionText}"
                        } else {
                            dateText
                        },
                        color = palette.text2,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            // Bottom-left frosted Live Speed + Heading + Trip Distance pill
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(palette.surface.copy(alpha = 0.88f))
                    .border(1.dp, palette.line, RoundedCornerShape(18.dp))
                    .clickable { onOpenTab(BetterAutoTab.MAP_TRIP) }
                    .padding(horizontal = 15.dp, vertical = 9.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        if (trip.hasFix) speedVal.toString() else "--",
                        style = TextStyle(
                            color = palette.accent,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(speedUnit, color = palette.text2, fontSize = 13.sp, modifier = Modifier.padding(bottom = 5.dp))
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        if (navState.active) BetterAutoNavMath.formatDuration(navState.remainingDurationSec)
                        else if (trip.hasFix) trip.cardinalDirection() else "GPS",
                        color = palette.emerald,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        if (navState.active) BetterAutoNavMath.formatDistance(navState.remainingDistanceMeters, useMph)
                        else String.format(Locale.getDefault(), "%.1f %s", distVal, distUnit),
                        style = TextStyle(
                            color = palette.text2,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                }
            }
        }

        // Right column: Album-Tinted Music Widget + Switchable Secondary Home Widget
        Column(
            Modifier.weight(1.12f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Now Playing Music Widget with album-art tint & live progress strip
            val musicShape = RoundedCornerShape(24.dp)
            Column(
                Modifier
                    .weight(1.06f)
                    .fillMaxWidth()
                    .clip(musicShape)
                    .background(
                        Brush.linearGradient(
                            listOf(albumTint.copy(alpha = if (palette.isDark) 0.22f else 0.14f), palette.surface),
                        ),
                    )
                    .border(1.dp, albumTint.copy(alpha = 0.42f), musicShape)
                    .clickable { onOpenTab(BetterAutoTab.MUSIC) }
                    .padding(16.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AlbumArtBox(palette = palette, nowPlaying = nowPlaying, size = 64.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            nowPlaying.title.ifBlank { stringResource(R.string.ba_music_idle) },
                            color = palette.text,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            nowPlaying.artist.ifBlank {
                                nowPlaying.appName.ifBlank { stringResource(R.string.ba_music_tap_play) }
                            },
                            color = palette.text2,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (nowPlaying.durationMs > 1_000L) {
                    Spacer(Modifier.height(10.dp))
                    val frac = (nowPlaying.estimatedPositionMs(elapsedMs).toFloat() / nowPlaying.durationMs.toFloat())
                        .coerceIn(0f, 1f)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(palette.line),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(frac)
                                .fillMaxHeight()
                                .background(albumTint),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundActionButton(palette, CockpitGlyph.PREV, 48.dp) { BetterAutoState.mediaPrevious(context) }
                    RoundActionButton(
                        palette = palette,
                        glyph = if (nowPlaying.playing) CockpitGlyph.PAUSE else CockpitGlyph.PLAY,
                        size = 56.dp,
                        primary = true,
                    ) { BetterAutoState.mediaPlayPause(context) }
                    RoundActionButton(palette, CockpitGlyph.NEXT, 48.dp) { BetterAutoState.mediaNext(context) }
                }
            }

            // Switchable Secondary Widget (Notifications / Calendar / Favorites / YouTube Quick Launch)
            CockpitCard(
                palette = palette,
                modifier = Modifier.weight(0.94f).fillMaxWidth(),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MiniModeChip(palette, "Inbox", secondaryWidget == HomeSecondaryWidget.AUTO) {
                        onSelectSecondaryWidget(HomeSecondaryWidget.AUTO)
                    }
                    MiniModeChip(palette, stringResource(R.string.ba_home_calendar), secondaryWidget == HomeSecondaryWidget.CALENDAR) {
                        onSelectSecondaryWidget(HomeSecondaryWidget.CALENDAR)
                    }
                    MiniModeChip(palette, stringResource(R.string.ba_phone_favorites), secondaryWidget == HomeSecondaryWidget.FAVORITES) {
                        onSelectSecondaryWidget(HomeSecondaryWidget.FAVORITES)
                    }
                    MiniModeChip(palette, stringResource(R.string.ba_home_youtube), secondaryWidget == HomeSecondaryWidget.YOUTUBE) {
                        onSelectSecondaryWidget(HomeSecondaryWidget.YOUTUBE)
                    }
                }
                Spacer(Modifier.height(10.dp))
                when (secondaryWidget) {
                    HomeSecondaryWidget.AUTO -> {
                        val latest = notifications.firstOrNull()
                        if (latest != null) {
                            Column(Modifier.fillMaxWidth().clickable { onOpenTab(BetterAutoTab.NOTIFICATIONS) }) {
                                Text(
                                    "${latest.sender} · ${latest.appName}",
                                    color = palette.text,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    if (privacyMode) stringResource(R.string.ba_privacy_hidden) else latest.text,
                                    color = palette.text2,
                                    fontSize = 15.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            Row(
                                Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                QuickShortcutChip(palette, stringResource(R.string.ba_tab_youtube), Modifier.weight(1f), accent = true) {
                                    onOpenTab(BetterAutoTab.YOUTUBE)
                                }
                                QuickShortcutChip(palette, stringResource(R.string.ba_tab_phone), Modifier.weight(1f)) {
                                    onOpenTab(BetterAutoTab.PHONE)
                                }
                                QuickShortcutChip(palette, stringResource(R.string.ba_switch_aa), Modifier.weight(1f)) {
                                    onSwitchToAa()
                                }
                            }
                        }
                    }
                    HomeSecondaryWidget.CALENDAR -> {
                        val nextEv = calendarEvents.firstOrNull()
                        if (nextEv != null) {
                            val fmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        nextEv.location?.let { loc ->
                                            onOpenTab(BetterAutoTab.MAP_TRIP)
                                            BetterAutoNavigator.searchPlaces(
                                                context, loc,
                                                if (trip.hasFix) trip.latitude else null,
                                                if (trip.hasFix) trip.longitude else null,
                                            )
                                        }
                                    },
                            ) {
                                Text(
                                    if (nextEv.allDay) "All day · ${nextEv.title}" else "${fmt.format(Date(nextEv.startMs))} · ${nextEv.title}",
                                    color = palette.text,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                nextEv.location?.let { loc ->
                                    Spacer(Modifier.height(4.dp))
                                    Text("📍 $loc (tap to navigate)", color = palette.accent, fontSize = 13.sp, maxLines = 1)
                                }
                            }
                        } else {
                            Text(
                                if (BetterAutoWeatherCalendar.hasCalendarPermission(context)) {
                                    "No upcoming events in the next 36 hours"
                                } else {
                                    "Grant Calendar permission in BetterAuto Settings to see your agenda"
                                },
                                color = palette.text2,
                                fontSize = 14.sp,
                            )
                        }
                    }
                    HomeSecondaryWidget.FAVORITES -> {
                        val favs = remember { BetterAutoState.loadFavorites(context) }
                        if (favs.isEmpty()) {
                            Text(stringResource(R.string.ba_phone_no_favorites), color = palette.text2, fontSize = 14.sp)
                        } else {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (f in favs.take(3)) {
                                    QuickShortcutChip(palette, "📞 ${f.name}", Modifier.weight(1f)) {
                                        BetterAutoState.dialNumber(context, f.number)
                                        BetterAutoState.showBanner("Calling ${f.name}")
                                    }
                                }
                            }
                        }
                    }
                    HomeSecondaryWidget.YOUTUBE -> {
                        Row(
                            Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            QuickShortcutChip(
                                palette,
                                if (ytStatus.playing) "▶ Resume Video" else "▶ Open YouTube",
                                Modifier.weight(1.3f),
                                accent = true,
                            ) { onOpenTab(BetterAutoTab.YOUTUBE) }
                            QuickShortcutChip(palette, "🎵 YT Music", Modifier.weight(1f)) {
                                BetterAutoYouTubeState.loadUrl(BetterAutoYouTubeUrls.MUSIC_URL)
                                onOpenTab(BetterAutoTab.YOUTUBE)
                            }
                            QuickShortcutChip(palette, "🎙 Voice", Modifier.weight(0.9f)) {
                                BetterAutoVoiceAssistant.startListening(context)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniModeChip(
    palette: CockpitPalette,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) palette.accent.copy(alpha = 0.2f) else palette.surface2)
            .border(1.dp, if (selected) palette.accent else palette.line, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            label,
            color = if (selected) palette.accent else palette.text2,
            fontSize = 12.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun MusicCockpitTab(
    palette: CockpitPalette,
    nowPlaying: NowPlayingState,
    mediaSessions: List<MediaControllerSummary>,
    elapsedMs: Long,
) {
    val context = LocalContext.current
    val hasAccess = remember { BetterAutoState.isNotificationAccessGranted(context) }
    val albumTint = remember(nowPlaying.accentArgb) {
        nowPlaying.accentArgb?.let { Color(it) } ?: palette.accent
    }
    val estPos = nowPlaying.estimatedPositionMs(elapsedMs)
    val dur = nowPlaying.durationMs
    val progress = if (dur > 0L) (estPos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f

    val shape = RoundedCornerShape(24.dp)
    Column(
        Modifier
            .fillMaxSize()
            .clip(shape)
            .background(
                Brush.radialGradient(
                    colors = listOf(albumTint.copy(alpha = if (palette.isDark) 0.28f else 0.18f), palette.surface),
                ),
            )
            .border(1.dp, albumTint.copy(alpha = 0.45f), shape)
            .padding(18.dp),
    ) {
        // Active Media Session & Quick App Switcher row
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (s in mediaSessions) {
                val active = s.packageName == nowPlaying.packageName
                MiniModeChip(
                    palette = palette,
                    label = (if (s.playing) "♫ " else "") + s.appName,
                    selected = active,
                ) { BetterAutoState.switchMediaApp(context, s.packageName) }
            }
            val quickApps = listOf(
                "Spotify" to "com.spotify.music",
                "YT Music" to "com.google.android.apps.youtube.music",
                "SoundCloud" to "com.soundcloud.android",
            )
            for ((name, pkg) in quickApps) {
                if (mediaSessions.none { it.packageName == pkg } &&
                    context.packageManager.getLaunchIntentForPackage(pkg) != null
                ) {
                    MiniModeChip(palette, name, false) {
                        BetterAutoState.switchMediaApp(context, pkg)
                    }
                }
            }
            MiniModeChip(palette, "▶ YouTube", false) {
                BetterAutoState.selectTab(BetterAutoTab.YOUTUBE)
            }
        }

        Spacer(Modifier.height(12.dp))

        Row(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(22.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AlbumArtBox(palette = palette, nowPlaying = nowPlaying, size = 180.dp)
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
                Text(
                    nowPlaying.appName.ifBlank { stringResource(R.string.ba_tab_music) }.uppercase(),
                    color = albumTint,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.4.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    nowPlaying.title.ifBlank { stringResource(R.string.ba_music_idle) },
                    color = palette.text,
                    fontSize = 26.sp,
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
                    fontSize = 17.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                // Interactive Scrub / Seek Progress Bar
                if (dur > 1_000L) {
                    Spacer(Modifier.height(14.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(26.dp)
                            .pointerInput(dur) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull() ?: continue
                                        if (ch.pressed && size.width > 0) {
                                            val f = (ch.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                                            BetterAutoState.mediaSeekTo((dur * f).toLong())
                                            ch.consume()
                                        }
                                    }
                                }
                            },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(palette.line),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(progress)
                                    .fillMaxHeight()
                                    .background(albumTint),
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatMediaMs(estPos), color = palette.text2, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(formatMediaMs(dur), color = palette.text2, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(Modifier.height(16.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RoundActionButton(palette, CockpitGlyph.VOL_DOWN, 52.dp) { BetterAutoState.adjustVolume(context, up = false) }
                    RoundActionButton(palette, CockpitGlyph.PREV, 60.dp) { BetterAutoState.mediaPrevious(context) }
                    RoundActionButton(
                        palette = palette,
                        glyph = if (nowPlaying.playing) CockpitGlyph.PAUSE else CockpitGlyph.PLAY,
                        size = 72.dp,
                        primary = true,
                    ) { BetterAutoState.mediaPlayPause(context) }
                    RoundActionButton(palette, CockpitGlyph.NEXT, 60.dp) { BetterAutoState.mediaNext(context) }
                    RoundActionButton(palette, CockpitGlyph.VOL_UP, 52.dp) { BetterAutoState.adjustVolume(context, up = true) }
                }
            }
        }
    }
}

@Composable
private fun MapTripCockpitTab(
    palette: CockpitPalette,
    trip: TripGpsState,
    navState: NavProgressState,
    useMph: Boolean,
    onResetTrip: () -> Unit,
    onSwitchToAa: () -> Unit,
) {
    val context = LocalContext.current
    val searchResults by BetterAutoNavigator.searchResults.collectAsState()
    val searching by BetterAutoNavigator.searching.collectAsState()
    var showSearchDrawer by remember { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    // Open search results drawer automatically when voice search fills results
    LaunchedEffect(searchResults) {
        if (searchResults.isNotEmpty()) showSearchDrawer = true
    }

    val savedPlaces = remember(showSearchDrawer) { BetterAutoNavigator.loadSavedPlaces(context) }
    val recentPlaces = remember(showSearchDrawer) { BetterAutoNavigator.loadRecentPlaces(context) }
    val companionInstalled = remember { BetterAutoCompanion.inspect(context).installed }
    val unit = if (useMph) "mph" else "km/h"
    val distUnit = if (useMph) "mi" else "km"
    val speed = if (useMph) (trip.speedKmh * 0.621371f).roundToInt() else trip.speedKmh.roundToInt()
    val avg = if (useMph) (trip.avgSpeedKmh * 0.621371f).roundToInt() else trip.avgSpeedKmh.roundToInt()
    val max = if (useMph) (trip.maxSpeedKmh * 0.621371f).roundToInt() else trip.maxSpeedKmh.roundToInt()
    val dist = if (useMph) trip.distanceMeters / 1609.344 else trip.distanceMeters / 1000.0
    val mins = trip.elapsedSec / 60L
    val secs = trip.elapsedSec % 60L

    val startNavTo: (NavDestination) -> Unit = { dest ->
        val fromLat = if (trip.hasFix) trip.latitude else 30.0444
        val fromLon = if (trip.hasFix) trip.longitude else 31.2357
        BetterAutoNavigator.startNavigation(context, fromLat, fromLon, dest)
        showSearchDrawer = false
        showKeyboard = false
        BetterAutoNavigator.clearSearch()
    }

    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            // Left 62%: Full interactive Live GPS Road Map + Turn-by-Turn Maneuver HUD!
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
                    activeRoute = navState.route,
                )

                // Active Turn-by-Turn Next Maneuver Banner at Top of Map
                if (navState.active) {
                    val man = navState.nextManeuver ?: navState.currentManeuver
                    Row(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(10.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xEB0C4A6E))
                            .border(1.5.dp, Color(0xFF38BDF8), RoundedCornerShape(18.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (navState.loading) "⏳" else maneuverArrow(man?.kind ?: ManeuverKind.STRAIGHT),
                            color = Color.White,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (navState.loading) "Calculating route..."
                                else BetterAutoNavMath.formatDistance(navState.distanceToTurnMeters, useMph),
                                color = Color(0xFF7DD3FC),
                                fontSize = 20.sp,
                                fontWeight = FontWeight.ExtraBold,
                            )
                            Text(
                                man?.instruction ?: navState.route?.destination?.name.orEmpty(),
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        QuickShortcutChip(palette, if (navState.voiceMuted) "🔇" else "🔊") {
                            BetterAutoNavigator.toggleVoiceMute(context)
                        }
                        Spacer(Modifier.width(6.dp))
                        QuickShortcutChip(palette, stringResource(R.string.ba_nav_stop), accent = true) {
                            BetterAutoNavigator.stopNavigation()
                        }
                    }
                } else {
                    // Quick Floating "Search / Navigate" + Voice buttons at top-right of map
                    Row(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QuickShortcutChip(palette, stringResource(R.string.ba_nav_search), accent = true) {
                            showSearchDrawer = true
                            showKeyboard = true
                        }
                        QuickShortcutChip(palette, "🎙") {
                            BetterAutoVoiceAssistant.startListening(context)
                        }
                    }
                }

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
                            fontSize = 30.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    Text(unit, color = palette.text2, fontSize = 13.sp, modifier = Modifier.padding(bottom = 5.dp))
                    Text(
                        if (trip.hasFix) trip.cardinalDirection() else "GPS",
                        color = palette.emerald,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
            }

            // Right 38%: Active Route Summary / Saved Places / Trip Computer + External Nav Shortcuts
            Column(Modifier.weight(1.0f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CockpitCard(palette = palette, modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (navState.active && navState.route != null) {
                        Text(
                            navState.route.destination.name,
                            color = palette.text,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TripMetric(palette, "ETA", BetterAutoNavMath.formatDuration(navState.remainingDurationSec))
                            TripMetric(palette, "Left", BetterAutoNavMath.formatDistance(navState.remainingDistanceMeters, useMph))
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Engine: ${navState.route.providerName}",
                            color = palette.text2,
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.weight(1f))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QuickShortcutChip(palette, stringResource(R.string.ba_nav_search), Modifier.weight(1f)) {
                                showSearchDrawer = true
                            }
                            QuickShortcutChip(palette, stringResource(R.string.ba_nav_stop), Modifier.weight(1f), accent = true) {
                                BetterAutoNavigator.stopNavigation()
                            }
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.ba_trip_title), color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                            Spacer(Modifier.weight(1f))
                            MiniModeChip(palette, stringResource(R.string.ba_nav_search), true) {
                                showSearchDrawer = true
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TripMetric(palette, stringResource(R.string.ba_trip_distance), String.format(Locale.getDefault(), "%.1f %s", dist, distUnit))
                            TripMetric(palette, stringResource(R.string.ba_trip_time), String.format(Locale.getDefault(), "%02d:%02d", mins, secs))
                        }
                        Spacer(Modifier.height(8.dp))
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

        // Destination Search & Saved/Recent Picker Drawer
        if (showSearchDrawer) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(22.dp))
                    .background(palette.surface.copy(alpha = 0.97f))
                    .border(1.5.dp, palette.accent, RoundedCornerShape(22.dp)),
            ) {
                if (showKeyboard) {
                    CarOnScreenKeyboardOverlay(
                        title = "Find Place",
                        query = searchQuery,
                        placeholder = "Address, landmark, street, or city...",
                        surfaceColor = palette.surface,
                        surface2Color = palette.surface2,
                        lineColor = palette.line,
                        textColor = palette.text,
                        mutedTextColor = palette.text2,
                        accentColor = palette.accent,
                        onQueryChange = { searchQuery = it },
                        onSubmit = {
                            if (searchQuery.isNotBlank()) {
                                BetterAutoNavigator.searchPlaces(
                                    context,
                                    searchQuery,
                                    if (trip.hasFix) trip.latitude else null,
                                    if (trip.hasFix) trip.longitude else null,
                                )
                                showKeyboard = false
                            }
                        },
                        onClose = { showKeyboard = false },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QuickShortcutChip(palette, "⌨ Type Destination", accent = true) { showKeyboard = true }
                            QuickShortcutChip(palette, "🎙 Voice Search") {
                                BetterAutoVoiceAssistant.startListening(context)
                            }
                            Spacer(Modifier.weight(1f))
                            QuickShortcutChip(palette, "✕ Close") {
                                showSearchDrawer = false
                                BetterAutoNavigator.clearSearch()
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        if (searching) {
                            Text("Searching OpenStreetMap (Photon)...", color = palette.accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        } else if (searchResults.isNotEmpty()) {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(searchResults) { res ->
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(palette.surface2)
                                            .border(1.dp, palette.line, RoundedCornerShape(16.dp))
                                            .clickable { startNavTo(res.destination) }
                                            .padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(res.destination.name, color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                                            res.destination.address?.let {
                                                Text(it, color = palette.text2, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                        res.distanceMeters?.let { dm ->
                                            Text(
                                                BetterAutoNavMath.formatDistance(dm, useMph),
                                                color = palette.accent,
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.ba_nav_saved), color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
                                    Spacer(Modifier.height(8.dp))
                                    if (savedPlaces.isEmpty()) {
                                        Text("Save Home or Work in BetterAuto Settings", color = palette.text2, fontSize = 14.sp)
                                    } else {
                                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            items(savedPlaces) { p ->
                                                QuickShortcutChip(palette, "★ ${p.name}", Modifier.fillMaxWidth(), accent = true) {
                                                    startNavTo(p)
                                                }
                                            }
                                        }
                                    }
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.ba_nav_recent), color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
                                    Spacer(Modifier.height(8.dp))
                                    if (recentPlaces.isEmpty()) {
                                        Text("No recent destinations yet", color = palette.text2, fontSize = 14.sp)
                                    } else {
                                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            items(recentPlaces) { p ->
                                                QuickShortcutChip(palette, p.name, Modifier.fillMaxWidth()) {
                                                    startNavTo(p)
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
    }
}

@Composable
private fun TripMetric(palette: CockpitPalette, label: String, value: String) {
    Column {
        Text(label, color = palette.text2, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        Text(
            value,
            style = TextStyle(
                color = palette.text,
                fontSize = 19.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

@Composable
private fun PhoneCockpitTab(palette: CockpitPalette, compact: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var subTab by remember { mutableStateOf(PhoneSubTab.FAVORITES) }
    var digits by remember { mutableStateOf("") }
    var micMuted by remember { mutableStateOf(false) }
    val inCall = remember { BetterAutoPhoneBook.isInActiveCall(context) }
    val favorites = remember { BetterAutoState.loadFavorites(context) }
    val recents by BetterAutoPhoneBook.recents.collectAsState()
    val contacts by BetterAutoPhoneBook.contacts.collectAsState()
    val contactsListState = rememberLazyListState()

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Sub-tab selector + Active Call controls
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            MiniModeChip(palette, stringResource(R.string.ba_phone_favorites), subTab == PhoneSubTab.FAVORITES) {
                subTab = PhoneSubTab.FAVORITES
            }
            MiniModeChip(palette, stringResource(R.string.ba_phone_recents), subTab == PhoneSubTab.RECENTS) {
                subTab = PhoneSubTab.RECENTS
                BetterAutoPhoneBook.refreshAsync(context)
            }
            MiniModeChip(palette, stringResource(R.string.ba_phone_contacts), subTab == PhoneSubTab.CONTACTS) {
                subTab = PhoneSubTab.CONTACTS
                BetterAutoPhoneBook.refreshAsync(context)
            }
            MiniModeChip(palette, stringResource(R.string.ba_phone_keypad), subTab == PhoneSubTab.KEYPAD) {
                subTab = PhoneSubTab.KEYPAD
            }
            Spacer(Modifier.weight(1f))
            if (inCall) {
                QuickShortcutChip(palette, if (micMuted) "🔇 Unmute" else "🎙 Mute Call", accent = micMuted) {
                    micMuted = BetterAutoPhoneBook.toggleMicMute(context)
                }
            }
        }

        when (subTab) {
            PhoneSubTab.FAVORITES -> {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CockpitCard(palette = palette, modifier = Modifier.weight(1f).fillMaxHeight()) {
                        Text(stringResource(R.string.ba_phone_favorites), color = palette.text, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
                        Spacer(Modifier.height(10.dp))
                        if (favorites.isEmpty()) {
                            Text(stringResource(R.string.ba_phone_no_favorites), color = palette.text2, fontSize = 15.sp)
                        } else {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(favorites) { fav ->
                                    ContactDialRow(palette, fav.name, fav.number, null) {
                                        BetterAutoState.dialNumber(context, fav.number)
                                        BetterAutoState.showBanner("Calling ${fav.name}")
                                    }
                                }
                            }
                        }
                    }
                    // Show compact Keypad alongside Favorites on wide screens!
                    if (!compact) {
                        KeypadCard(palette, digits, { digits = it }, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
            PhoneSubTab.RECENTS -> {
                CockpitCard(palette = palette, modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (!BetterAutoPhoneBook.hasCallLogPermission(context)) {
                        Text("Grant Call Log permission in BetterAuto Settings to view recent calls.", color = palette.text2, fontSize = 16.sp)
                    } else if (recents.isEmpty()) {
                        Text("No recent calls found.", color = palette.text2, fontSize = 16.sp)
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(recents, key = { it.id }) { call ->
                                ContactDialRow(palette, call.name, call.number, call.typeBadge()) {
                                    BetterAutoState.dialNumber(context, call.number)
                                    BetterAutoState.showBanner("Calling ${call.name}")
                                }
                            }
                        }
                    }
                }
            }
            PhoneSubTab.CONTACTS -> {
                CockpitCard(palette = palette, modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (!BetterAutoPhoneBook.hasContactsPermission(context)) {
                        Text("Grant Contacts permission in BetterAuto Settings to browse your A–Z phonebook.", color = palette.text2, fontSize = 16.sp)
                    } else if (contacts.isEmpty()) {
                        Text("No contacts loaded.", color = palette.text2, fontSize = 16.sp)
                    } else {
                        // A-Z Alphabet Jump Bar (upstream BetterAuto AlphabetJump parity!)
                        val letters = remember(contacts) { contacts.map { it.initial }.distinct() }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            for (ch in letters) {
                                MiniModeChip(palette, ch.toString(), false) {
                                    val idx = contacts.indexOfFirst { it.initial == ch }
                                    if (idx >= 0) {
                                        scope.launch { contactsListState.animateScrollToItem(idx) }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(state = contactsListState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(contacts) { c ->
                                ContactDialRow(palette, c.name, c.number, null) {
                                    BetterAutoState.dialNumber(context, c.number)
                                    BetterAutoState.showBanner("Calling ${c.name}")
                                }
                            }
                        }
                    }
                }
            }
            PhoneSubTab.KEYPAD -> {
                KeypadCard(palette, digits, { digits = it }, Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ContactDialRow(
    palette: CockpitPalette,
    name: String,
    number: String,
    badge: String?,
    onDial: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surface2)
            .border(1.dp, palette.line, RoundedCornerShape(16.dp))
            .clickable(onClick = onDial)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CockpitIcon(CockpitGlyph.PHONE, palette.emerald, 20.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(number, color = palette.text2, fontSize = 14.sp, maxLines = 1)
        }
        if (badge != null) {
            StatusPill(badge, if (badge == "MISSED") palette.accent else palette.emerald)
        }
    }
}

@Composable
private fun KeypadCard(
    palette: CockpitPalette,
    digits: String,
    onDigitsChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    CockpitCard(palette = palette, modifier = modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                digits.ifEmpty { stringResource(R.string.ba_phone_enter_number) },
                style = TextStyle(
                    color = if (digits.isEmpty()) palette.text2 else palette.text,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFeatureSettings = "tnum",
                ),
                modifier = Modifier.weight(1f),
                maxLines = 1,
            )
            if (digits.isNotEmpty()) {
                QuickShortcutChip(palette, "⌫") { onDigitsChange(digits.dropLast(1)) }
            }
        }
        Spacer(Modifier.height(8.dp))
        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("*", "0", "#"),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (r in rows) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (k in r) {
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.surface2)
                                .border(1.dp, palette.line, RoundedCornerShape(14.dp))
                                .clickable { if (digits.length < 18) onDigitsChange(digits + k) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(k, color = palette.text, fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(24.dp))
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
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
            )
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
    var appFilter by remember { mutableStateOf<String?>(null) }

    val apps = remember(notifications) { notifications.map { it.appName }.distinct() }
    val filtered = remember(notifications, appFilter) {
        if (appFilter == null) notifications else notifications.filter { it.appName == appFilter }
    }

    CockpitCard(palette = palette, modifier = Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.ba_tab_notifications), color = palette.text, fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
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
        if (apps.size > 1) {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MiniModeChip(palette, "All (${notifications.size})", appFilter == null) { appFilter = null }
                for (a in apps) {
                    MiniModeChip(palette, a, appFilter == a) { appFilter = a }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        when {
            !granted -> {
                Text(stringResource(R.string.ba_notif_needs_access), color = palette.text2, fontSize = 16.sp)
            }
            filtered.isEmpty() -> {
                Text(stringResource(R.string.ba_notif_empty), color = palette.text2, fontSize = 16.sp)
            }
            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(filtered, key = { it.key }) { item ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(palette.surface2)
                                .border(1.dp, palette.line, RoundedCornerShape(18.dp))
                                .padding(14.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(item.sender, color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
                                Text(item.appName, color = palette.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.width(8.dp))
                                MiniModeChip(palette, stringResource(R.string.ba_notif_read), false) {
                                    BetterAutoState.readNotificationAloud(context, item)
                                }
                                Spacer(Modifier.width(6.dp))
                                MiniModeChip(palette, "✕", false) {
                                    BetterAutoState.dismissNotification(item.key)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (privacyMode) stringResource(R.string.ba_privacy_hidden) else item.text,
                                color = palette.text2,
                                fontSize = 15.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.canReply && !privacyMode) {
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    QuickShortcutChip(palette, stringResource(R.string.ba_notif_dictate), accent = true) {
                                        BetterAutoVoiceAssistant.startListening(context, dictateReplyFor = item)
                                    }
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
private fun IncomingNotificationBanner(
    palette: CockpitPalette,
    item: CarNotifItem,
    privacyMode: Boolean,
    onReadAloud: () -> Unit,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth(0.92f)
            .clip(RoundedCornerShape(20.dp))
            .background(palette.surface.copy(alpha = 0.96f))
            .border(1.5.dp, palette.accent, RoundedCornerShape(20.dp))
            .clickable(onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CockpitIcon(CockpitGlyph.BELL, palette.accent, 22.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("${item.sender} · ${item.appName}", color = palette.text, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            Text(
                if (privacyMode) stringResource(R.string.ba_privacy_hidden) else item.text,
                color = palette.text2,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        MiniModeChip(palette, "🔊", true, onReadAloud)
        Spacer(Modifier.width(6.dp))
        MiniModeChip(palette, "✕", false, onDismiss)
    }
}

@Composable
private fun VoiceAssistantOverlay(
    palette: CockpitPalette,
    state: VoiceUiState,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .background(Color.Black.copy(alpha = 0.72f))
            .clickable(onClick = onCancel),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.68f)
                .clip(RoundedCornerShape(26.dp))
                .background(palette.surface)
                .border(2.dp, palette.accent, RoundedCornerShape(26.dp))
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(palette.accent.copy(alpha = 0.22f))
                    .border(2.dp, palette.accent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CockpitIcon(CockpitGlyph.MIC, palette.accent, 30.dp)
            }
            Spacer(Modifier.height(14.dp))
            Text(
                state.transcript.ifBlank { state.statusText },
                color = palette.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.transcript.isNotBlank() && state.statusText.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(state.statusText, color = palette.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(14.dp))
            QuickShortcutChip(palette, "Tap anywhere to close", onClick = onCancel)
        }
    }
}

@Composable
private fun VitalsCockpitTab(
    palette: CockpitPalette,
    liveStats: String,
    battery: PhoneBatteryState,
    powerSaveOn: Boolean,
    obd: ObdManager.ObdSnapshot,
    audio: ShizukuAudioRouter.AudioRouterState,
    carName: String,
    linkName: String,
    useMph: Boolean,
    onToggleUnits: () -> Unit,
    onScanDtcs: () -> Unit,
    onClearDtcs: () -> Unit,
    onSwitchToAa: () -> Unit,
) {
    val allDtcs = remember(obd.storedDtcs, obd.pendingDtcs) { obd.storedDtcs + obd.pendingDtcs }

    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        // Left: Live OBD-II Vehicle Telemetry + Plain-English Fault Codes (upstream BetterAuto Vehicle parity!)
        CockpitCard(palette = palette, modifier = Modifier.weight(1.12f).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.obd_screen_title), color = palette.text, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        if (obd.isLive) obd.deviceName else stringResource(R.string.obd_cockpit_standby),
                        color = if (obd.isLive) palette.emerald else palette.text2,
                        fontSize = 13.sp,
                    )
                }
                if (obd.isLive) {
                    MiniModeChip(palette, stringResource(R.string.obd_scan_dtcs_btn), obd.milOn, onScanDtcs)
                    if (allDtcs.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        MiniModeChip(palette, stringResource(R.string.ba_dtc_clear), false, onClearDtcs)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ObdCockpitMiniTile(
                    palette,
                    stringResource(R.string.obd_gauge_voltage),
                    obd.batteryVolts?.let { String.format(Locale.US, "%.1fV", it) } ?: "--",
                    if ((obd.batteryVolts ?: 14.0) < 12.0) palette.amber else palette.emerald,
                    Modifier.weight(1f),
                )
                ObdCockpitMiniTile(
                    palette,
                    "Fuel / Thr",
                    obd.fuelLevelPct?.let { "${it.roundToInt()}%" }
                        ?: obd.throttlePct?.let { "${it.roundToInt()}%" }
                        ?: "--",
                    palette.text,
                    Modifier.weight(1f),
                )
                ObdCockpitMiniTile(
                    palette,
                    "DTCs",
                    if (obd.isLive) allDtcs.size.toString() else "--",
                    if (obd.milOn || allDtcs.isNotEmpty()) palette.amber else palette.emerald,
                    Modifier.weight(1f),
                )
            }
            if (allDtcs.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(allDtcs) { dtc ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.amber.copy(alpha = 0.14f))
                                .border(1.dp, palette.amber.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(dtc.code, color = palette.amber, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                BetterAutoDtcLibrary.describe(dtc.code),
                                color = palette.text,
                                fontSize = 13.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        // Right: Bridge, Lossless Audio Router & Phone Vitals
        CockpitCard(palette = palette, modifier = Modifier.weight(1.0f).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ba_vitals_title), color = palette.text, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
                    Text(carName, color = palette.text2, fontSize = 13.sp)
                }
                MiniModeChip(palette, if (useMph) "mph" else "km/h", false, onToggleUnits)
                Spacer(Modifier.width(6.dp))
                MiniModeChip(palette, stringResource(R.string.ba_switch_aa), true, onSwitchToAa)
            }
            Spacer(Modifier.height(8.dp))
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
                        (if (battery.charging) " ⚡" else "") +
                        (if (powerSaveOn) " (Power Save ON!)" else "")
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
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface2)
            .border(1.dp, palette.line, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(label, color = palette.text2, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(
            value,
            style = TextStyle(
                color = valueColor,
                fontSize = 19.sp,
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
            Modifier.fillMaxWidth().padding(vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = palette.text2, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                value,
                style = TextStyle(
                    color = palette.text,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier
            .clip(shape)
            .background(palette.surface)
            .border(1.dp, palette.line, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(16.dp),
    ) {
        content()
    }
}

@Composable
private fun AlbumArtBox(palette: CockpitPalette, nowPlaying: NowPlayingState, size: Dp) {
    val shape = RoundedCornerShape(18.dp)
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
            .clip(RoundedCornerShape(16.dp))
            .background(if (accent) palette.accent.copy(alpha = 0.2f) else palette.surface2)
            .border(1.dp, if (accent) palette.accent else palette.line, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (accent) palette.accent else palette.text,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun maneuverArrow(kind: ManeuverKind): String = when (kind) {
    ManeuverKind.LEFT -> "⬅"
    ManeuverKind.SLIGHT_LEFT -> "↖"
    ManeuverKind.SHARP_LEFT -> "↙"
    ManeuverKind.RIGHT -> "➡"
    ManeuverKind.SLIGHT_RIGHT -> "↗"
    ManeuverKind.SHARP_RIGHT -> "↘"
    ManeuverKind.UTURN -> "↩"
    ManeuverKind.ROUNDABOUT -> "↻"
    ManeuverKind.ARRIVE -> "🏁"
    else -> "⬆"
}

private fun formatMediaMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60L
    val s = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", m, s)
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
            CockpitGlyph.YOUTUBE -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.10f, h * 0.22f),
                    size = Size(w * 0.80f, h * 0.56f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.16f, w * 0.16f),
                    style = stroke,
                )
                val p = Path().apply {
                    moveTo(w * 0.42f, h * 0.36f)
                    lineTo(w * 0.68f, h * 0.50f)
                    lineTo(w * 0.42f, h * 0.64f)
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
            CockpitGlyph.MIC -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.36f, h * 0.16f),
                    size = Size(w * 0.28f, h * 0.44f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.14f, w * 0.14f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.24f, h * 0.36f),
                    size = Size(w * 0.52f, h * 0.34f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.70f), Offset(w * 0.50f, h * 0.86f), strokeWidth = w * 0.095f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.36f, h * 0.86f), Offset(w * 0.64f, h * 0.86f), strokeWidth = w * 0.095f, cap = StrokeCap.Round)
            }
        }
    }
}
