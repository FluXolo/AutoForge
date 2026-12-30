package dev.caraalink.betterauto

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URLEncoder
import java.util.Locale

data class YouTubeLiveStatus(
    val currentUrl: String = BetterAutoYouTubeUrls.HOME_URL,
    val title: String = "YouTube",
    val playing: Boolean = false,
    val hasVideo: Boolean = false,
    val currentSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val playbackRate: Float = 1.0f,
    val fullscreen: Boolean = false,
    val softwareLayer: Boolean = false,
    val loading: Boolean = false,
)

/**
 * Pure-JVM URL sanitizer, YouTube link parser, and strict HTTPS domain allowlist so external
 * popups or `intent://` redirects can never hijack the car display.
 */
object BetterAutoYouTubeUrls {

    const val HOME_URL = "https://m.youtube.com/"
    const val MUSIC_URL = "https://music.youtube.com/"
    const val SUBS_URL = "https://m.youtube.com/feed/subscriptions"
    const val HISTORY_URL = "https://m.youtube.com/feed/history"
    const val TRENDING_URL = "https://m.youtube.com/feed/trending"
    const val SHORTS_URL = "https://m.youtube.com/shorts"

    private val ALLOWED_HOSTS = setOf(
        "youtube.com",
        "m.youtube.com",
        "www.youtube.com",
        "music.youtube.com",
        "youtu.be",
        "accounts.google.com",
        "accounts.youtube.com",
        "consent.youtube.com",
        "consent.google.com",
        "myaccount.google.com",
    )

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

    fun sectionUrl(section: String): String = when (section.lowercase()) {
        "music" -> MUSIC_URL
        "subscriptions", "subs" -> SUBS_URL
        "history" -> HISTORY_URL
        "trending" -> TRENDING_URL
        else -> HOME_URL
    }

    fun searchUrl(query: String): String {
        val q = query.trim()
        if (q.isEmpty()) return HOME_URL
        return "https://m.youtube.com/results?search_query=${URLEncoder.encode(q, "UTF-8")}"
    }

    fun isAllowedNavigationUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val host = extractHost(trimmed)?.lowercase() ?: return false
        return host in ALLOWED_HOSTS || host.endsWith(".youtube.com") || host.endsWith(".google.com")
    }

    /**
     * Extracts a canonical mobile watch URL (`https://m.youtube.com/watch?v=...`) from any
     * YouTube link or shared text (e.g. from the YouTube Android app's Share menu).
     */
    fun extractWatchUrl(sharedText: String): String? {
        val text = sharedText.trim()
        if (text.isEmpty()) return null
        val urlToken = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE).find(text)?.value
            ?: if (VIDEO_ID_REGEX.matches(text)) return "https://m.youtube.com/watch?v=$text" else return null
        val lower = urlToken.lowercase()
        val host = extractHost(urlToken)?.lowercase() ?: return null
        if (host == "youtu.be") {
            val id = urlToken.substringAfter("youtu.be/").substringBefore('?').substringBefore('&').substringBefore('/')
            if (VIDEO_ID_REGEX.matches(id)) return "https://m.youtube.com/watch?v=$id"
            return null
        }
        if (host == "youtube.com" || host.endsWith(".youtube.com")) {
            val vParam = Regex("[?&]v=([A-Za-z0-9_-]{11})").find(urlToken)?.groupValues?.get(1)
            if (vParam != null) return "https://m.youtube.com/watch?v=$vParam"
            val shortsId = Regex("/shorts/([A-Za-z0-9_-]{11})").find(urlToken)?.groupValues?.get(1)
            if (shortsId != null) return "https://m.youtube.com/watch?v=$shortsId"
            val liveId = Regex("/live/([A-Za-z0-9_-]{11})").find(urlToken)?.groupValues?.get(1)
            if (liveId != null) return "https://m.youtube.com/watch?v=$liveId"
            val embedId = Regex("/embed/([A-Za-z0-9_-]{11})").find(urlToken)?.groupValues?.get(1)
            if (embedId != null) return "https://m.youtube.com/watch?v=$embedId"
            if (lower.startsWith("https://")) return urlToken.replace("://www.youtube.com", "://m.youtube.com")
        }
        return null
    }

    internal fun extractHost(url: String): String? {
        val noScheme = url.substringAfter("://", "")
        if (noScheme.isEmpty()) return null
        return noScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
    }
}

/**
 * Shared command & live-status bus for BetterAuto's built-in YouTube Theater Player.
 * Allows voice commands, phone Share intents, and status-bar mini controls to steer the
 * live `WebView` mounted inside `BetterAutoPresentation` seamlessly.
 */
object BetterAutoYouTubeState {

    private val _status = MutableStateFlow(YouTubeLiveStatus())
    val status: StateFlow<YouTubeLiveStatus> = _status.asStateFlow()

    private val _pendingCommand = MutableStateFlow<Command?>(null)
    val pendingCommand: StateFlow<Command?> = _pendingCommand.asStateFlow()

    sealed interface Command {
        data class LoadUrl(val url: String, val seq: Long = System.nanoTime()) : Command
        data class EvalJs(val js: String, val seq: Long = System.nanoTime()) : Command
        data class Action(val kind: ActionKind, val seq: Long = System.nanoTime()) : Command
    }

    enum class ActionKind { BACK, FORWARD, RELOAD, TOGGLE_PLAY, SEEK_BACK_10, SEEK_FWD_10, NEXT_VIDEO, CYCLE_SPEED, TOGGLE_FULLSCREEN }

    fun loadUrl(url: String) {
        if (BetterAutoYouTubeUrls.isAllowedNavigationUrl(url)) {
            _pendingCommand.value = Command.LoadUrl(url)
        }
    }

    fun search(query: String) {
        _pendingCommand.value = Command.LoadUrl(BetterAutoYouTubeUrls.searchUrl(query))
    }

    /** Queues a shared or pasted YouTube URL from the phone straight onto the car screen. */
    fun openSharedLink(rawText: String): Boolean {
        val watchUrl = BetterAutoYouTubeUrls.extractWatchUrl(rawText) ?: return false
        _pendingCommand.value = Command.LoadUrl(watchUrl)
        BetterAutoState.selectTab(BetterAutoTab.YOUTUBE)
        BetterAutoState.showBanner("Opening YouTube video on car screen")
        return true
    }

    fun sendAction(kind: ActionKind) {
        _pendingCommand.value = Command.Action(kind)
    }

    internal fun consumeCommand(cmd: Command) {
        if (_pendingCommand.value === cmd) _pendingCommand.value = null
    }

    internal fun updateStatus(transform: (YouTubeLiveStatus) -> YouTubeLiveStatus) {
        _status.value = transform(_status.value)
    }
}

/**
 * Persistent YouTube Theater Host mounted inside `BetterAutoCockpitRoot`.
 *
 * Key automotive design guarantees:
 * 1. Instantiated with the `Presentation` context (`LocalContext.current`) and explicit
 *    hardware acceleration (`LAYER_TYPE_HARDWARE`, with 1-tap `LAYER_TYPE_SOFTWARE` fallback
 *    for virtual-display compatibility).
 * 2. Keeps the `WebView` mounted while switching to Map/Home/Vitals (background audio
 *    keep-alive with Page Visibility override so music/podcasts never pause mid-route!).
 * 3. Full `WebChromeClient.onShowCustomView` fullscreen video container right inside the
 *    Presentation with car-safe touch controls and an Exit Fullscreen pill.
 * 4. Built-in Car QWERTY Search Keyboard + Voice Search button (never depends on phone IME).
 */
@Composable
fun BetterAutoYouTubeLayer(
    visible: Boolean,
    isDark: Boolean,
    accentColor: Color,
    surfaceColor: Color,
    surface2Color: Color,
    lineColor: Color,
    textColor: Color,
    mutedTextColor: Color,
    onRequestVoiceYouTube: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val status by BetterAutoYouTubeState.status.collectAsState()
    val pendingCmd by BetterAutoYouTubeState.pendingCommand.collectAsState()
    var showSearchKeyboard by remember { mutableStateOf(false) }
    var searchText by remember { mutableStateOf("") }
    var softwareLayer by remember { mutableStateOf(AppSettings.betterAutoYouTubeSoftwareLayer(context)) }
    val bgAudioEnabled = remember(visible) { AppSettings.betterAutoYouTubeBgAudio(context) }

    val webViewHolder = remember { arrayOfNulls<WebView>(1) }
    val fullscreenContainerHolder = remember { arrayOfNulls<FrameLayout>(1) }
    val customViewHolder = remember { arrayOfNulls<View>(1) }
    val customCallbackHolder = remember { arrayOfNulls<WebChromeClient.CustomViewCallback>(1) }

    // Apply layer mode changes dynamically
    LaunchedEffect(softwareLayer) {
        webViewHolder[0]?.setLayerType(
            if (softwareLayer) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_HARDWARE,
            null,
        )
        BetterAutoYouTubeState.updateStatus { it.copy(softwareLayer = softwareLayer) }
    }

    // Handle background audio visibility policy when tab switches away from YouTube
    LaunchedEffect(visible, bgAudioEnabled) {
        val wv = webViewHolder[0] ?: return@LaunchedEffect
        if (visible) {
            runCatching { wv.onResume() }
            wv.evaluateJavascript(JS_KEEP_VISIBLE, null)
        } else {
            if (bgAudioEnabled) {
                // Keep WebView timers & media running while user views the Live Map!
                runCatching { wv.onResume() }
                wv.evaluateJavascript(JS_KEEP_VISIBLE, null)
            } else {
                wv.evaluateJavascript("var v=document.querySelector('video');if(v&&!v.paused)v.pause();", null)
            }
        }
    }

    // Execute queued commands (voice search, shared URLs, status bar Play/Pause)
    LaunchedEffect(pendingCmd) {
        val cmd = pendingCmd ?: return@LaunchedEffect
        val wv = webViewHolder[0] ?: return@LaunchedEffect
        BetterAutoYouTubeState.consumeCommand(cmd)
        when (cmd) {
            is BetterAutoYouTubeState.Command.LoadUrl -> wv.loadUrl(cmd.url)
            is BetterAutoYouTubeState.Command.EvalJs -> wv.evaluateJavascript(cmd.js, null)
            is BetterAutoYouTubeState.Command.Action -> when (cmd.kind) {
                BetterAutoYouTubeState.ActionKind.BACK -> if (wv.canGoBack()) wv.goBack()
                BetterAutoYouTubeState.ActionKind.FORWARD -> if (wv.canGoForward()) wv.goForward()
                BetterAutoYouTubeState.ActionKind.RELOAD -> wv.reload()
                BetterAutoYouTubeState.ActionKind.TOGGLE_PLAY -> wv.evaluateJavascript(JS_TOGGLE_PLAY, null)
                BetterAutoYouTubeState.ActionKind.SEEK_BACK_10 -> wv.evaluateJavascript(JS_SEEK_REL(-10), null)
                BetterAutoYouTubeState.ActionKind.SEEK_FWD_10 -> wv.evaluateJavascript(JS_SEEK_REL(10), null)
                BetterAutoYouTubeState.ActionKind.NEXT_VIDEO -> wv.evaluateJavascript(JS_NEXT_VIDEO, null)
                BetterAutoYouTubeState.ActionKind.CYCLE_SPEED -> wv.evaluateJavascript(JS_CYCLE_SPEED, null)
                BetterAutoYouTubeState.ActionKind.TOGGLE_FULLSCREEN -> {
                    if (customViewHolder[0] != null) {
                        runCatching { customCallbackHolder[0]?.onCustomViewHidden() }
                    } else {
                        wv.evaluateJavascript(JS_ENTER_FULLSCREEN, null)
                    }
                }
            }
        }
    }

    // Poll HTML5 <video> status once per second for crisp native car controls & status bar pill
    LaunchedEffect(Unit) {
        while (true) {
            val wv = webViewHolder[0]
            if (wv != null) {
                wv.evaluateJavascript(JS_POLL_STATE) { raw ->
                    parsePollResult(raw)?.let { parsed ->
                        BetterAutoYouTubeState.updateStatus { cur ->
                            cur.copy(
                                title = parsed.title.ifBlank { cur.title },
                                playing = parsed.playing,
                                hasVideo = parsed.hasVideo,
                                currentSec = parsed.currentSec,
                                durationSec = parsed.durationSec,
                                playbackRate = parsed.rate,
                            )
                        }
                    }
                }
            }
            delay(1_000L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { customCallbackHolder[0]?.onCustomViewHidden() }
            webViewHolder[0]?.let { wv ->
                runCatching { wv.stopLoading() }
                runCatching { wv.loadUrl("about:blank") }
                runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                runCatching { wv.onPause() }
                runCatching { wv.destroy() }
            }
            webViewHolder[0] = null
            BetterAutoYouTubeState.updateStatus { YouTubeLiveStatus() }
        }
    }

    val panelMod = if (visible) {
        modifier.fillMaxSize()
    } else {
        // Keep WebView mounted at 1x1dp off-corner so HTML5 audio continues seamlessly!
        Modifier.width(1.dp).height(1.dp)
    }

    Box(panelMod) {
        Column(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(22.dp))
                .background(surfaceColor)
                .border(1.dp, lineColor, RoundedCornerShape(22.dp)),
        ) {
            if (visible && !status.fullscreen) {
                // Top Car Control & Category Toolbar
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(surface2Color)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    YtPill("◀", surfaceColor, lineColor, textColor) {
                        BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.BACK)
                    }
                    YtPill("↻", surfaceColor, lineColor, textColor) {
                        BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.RELOAD)
                    }
                    YtPill(
                        label = "🔍 Search",
                        bg = if (showSearchKeyboard) accentColor.copy(alpha = 0.24f) else surfaceColor,
                        border = if (showSearchKeyboard) accentColor else lineColor,
                        fg = if (showSearchKeyboard) accentColor else textColor,
                    ) { showSearchKeyboard = !showSearchKeyboard }
                    YtPill("🎙 Voice", accentColor.copy(alpha = 0.18f), accentColor, accentColor) {
                        onRequestVoiceYouTube()
                    }
                    Row(
                        Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        YtPill("Home", surfaceColor, lineColor, textColor) {
                            BetterAutoYouTubeState.loadUrl(BetterAutoYouTubeUrls.HOME_URL)
                            showSearchKeyboard = false
                        }
                        YtPill("Music", surfaceColor, lineColor, textColor) {
                            BetterAutoYouTubeState.loadUrl(BetterAutoYouTubeUrls.MUSIC_URL)
                            showSearchKeyboard = false
                        }
                        YtPill("Subs", surfaceColor, lineColor, textColor) {
                            BetterAutoYouTubeState.loadUrl(BetterAutoYouTubeUrls.SUBS_URL)
                            showSearchKeyboard = false
                        }
                        YtPill("History", surfaceColor, lineColor, textColor) {
                            BetterAutoYouTubeState.loadUrl(BetterAutoYouTubeUrls.HISTORY_URL)
                            showSearchKeyboard = false
                        }
                    }
                    YtPill(
                        label = if (softwareLayer) "SW" else "HW",
                        bg = if (softwareLayer) accentColor.copy(alpha = 0.22f) else surfaceColor,
                        border = if (softwareLayer) accentColor else lineColor,
                        fg = if (softwareLayer) accentColor else mutedTextColor,
                    ) {
                        softwareLayer = !softwareLayer
                        AppSettings.setBetterAutoYouTubeSoftwareLayer(context, softwareLayer)
                        BetterAutoState.showBanner(
                            if (softwareLayer) "YouTube Software Video Layer ON" else "YouTube Hardware Video Layer ON",
                        )
                    }
                }
            }

            // Main WebView + Fullscreen Overlay Container
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        val root = FrameLayout(ctx)
                        val wv = createCarYouTubeWebView(
                            context = ctx,
                            isDark = isDark,
                            softwareLayer = softwareLayer,
                            onShowCustom = { view, cb ->
                                customViewHolder[0]?.let { prev ->
                                    fullscreenContainerHolder[0]?.removeView(prev)
                                }
                                customViewHolder[0] = view
                                customCallbackHolder[0] = cb
                                fullscreenContainerHolder[0]?.apply {
                                    visibility = View.VISIBLE
                                    addView(
                                        view,
                                        FrameLayout.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                        ),
                                    )
                                }
                                BetterAutoYouTubeState.updateStatus { it.copy(fullscreen = true) }
                            },
                            onHideCustom = {
                                customViewHolder[0]?.let { prev ->
                                    fullscreenContainerHolder[0]?.removeView(prev)
                                }
                                customViewHolder[0] = null
                                customCallbackHolder[0] = null
                                fullscreenContainerHolder[0]?.visibility = View.GONE
                                BetterAutoYouTubeState.updateStatus { it.copy(fullscreen = false) }
                            },
                        )
                        val fsContainer = FrameLayout(ctx).apply {
                            setBackgroundColor(android.graphics.Color.BLACK)
                            visibility = View.GONE
                        }
                        webViewHolder[0] = wv
                        fullscreenContainerHolder[0] = fsContainer
                        root.addView(
                            wv,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                        root.addView(
                            fsContainer,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                        val initialUrl = BetterAutoYouTubeUrls.sectionUrl(
                            AppSettings.betterAutoYouTubeStartSection(ctx),
                        )
                        wv.loadUrl(initialUrl)
                        root
                    },
                )

                // On-Screen Car QWERTY Search Keyboard overlay (no phone IME needed!)
                if (visible && showSearchKeyboard) {
                    CarOnScreenKeyboardOverlay(
                        title = "Search YouTube",
                        query = searchText,
                        placeholder = "Type song, artist, or channel...",
                        surfaceColor = surfaceColor,
                        surface2Color = surface2Color,
                        lineColor = lineColor,
                        textColor = textColor,
                        mutedTextColor = mutedTextColor,
                        accentColor = accentColor,
                        onQueryChange = { searchText = it },
                        onSubmit = {
                            if (searchText.isNotBlank()) {
                                BetterAutoYouTubeState.search(searchText)
                                showSearchKeyboard = false
                            }
                        },
                        onClose = { showSearchKeyboard = false },
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // Floating Exit Fullscreen button when HTML5 video is fullscreen
                if (visible && status.fullscreen) {
                    Row(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        YtPill(if (status.playing) "❚❚" else "▶", Color(0xCC11141B), accentColor, Color.White) {
                            BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.TOGGLE_PLAY)
                        }
                        YtPill("-10s", Color(0xCC11141B), lineColor, Color.White) {
                            BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.SEEK_BACK_10)
                        }
                        YtPill("+10s", Color(0xCC11141B), lineColor, Color.White) {
                            BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.SEEK_FWD_10)
                        }
                        YtPill("✕ Exit", accentColor, accentColor, Color.White) {
                            BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.TOGGLE_FULLSCREEN)
                        }
                    }
                }
            }

            // Bottom Theater Transport Bar (visible whenever a video is loaded & not fullscreen)
            if (visible && !status.fullscreen && status.hasVideo) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(surface2Color)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            status.title.removeSuffix(" - YouTube").ifBlank { "YouTube Video" },
                            color = textColor,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (status.durationSec > 1.0) {
                            Text(
                                "${formatYtTime(status.currentSec)} / ${formatYtTime(status.durationSec)}",
                                style = TextStyle(
                                    color = mutedTextColor,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                            )
                        }
                    }
                    YtPill("-10s", surfaceColor, lineColor, textColor) {
                        BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.SEEK_BACK_10)
                    }
                    YtPill(
                        if (status.playing) "❚❚ Pause" else "▶ Play",
                        accentColor,
                        accentColor,
                        Color.White,
                    ) { BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.TOGGLE_PLAY) }
                    YtPill("+10s", surfaceColor, lineColor, textColor) {
                        BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.SEEK_FWD_10)
                    }
                    YtPill("⏭", surfaceColor, lineColor, textColor) {
                        BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.NEXT_VIDEO)
                    }
                    YtPill("${status.playbackRate}x", surfaceColor, lineColor, textColor) {
                        BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.CYCLE_SPEED)
                    }
                    YtPill("⛶ Full", surfaceColor, accentColor, accentColor) {
                        BetterAutoYouTubeState.sendAction(BetterAutoYouTubeState.ActionKind.TOGGLE_FULLSCREEN)
                    }
                }
            }
        }
    }
}

/** Shared Car-Safe On-Screen QWERTY Keyboard overlay (reused by both YouTube Search & Map Search). */
@Composable
fun CarOnScreenKeyboardOverlay(
    title: String,
    query: String,
    placeholder: String,
    surfaceColor: Color,
    surface2Color: Color,
    lineColor: Color,
    textColor: Color,
    mutedTextColor: Color,
    accentColor: Color,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = remember {
        listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"),
            listOf("A", "S", "D", "F", "G", "H", "J", "K", "L"),
            listOf("Z", "X", "C", "V", "B", "N", "M"),
        )
    }
    Column(
        modifier
            .background(surfaceColor.copy(alpha = 0.97f))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Input bar + action buttons
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(surface2Color)
                    .border(1.5.dp, accentColor, RoundedCornerShape(14.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Text(
                    text = query.ifEmpty { placeholder },
                    color = if (query.isEmpty()) mutedTextColor else textColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            YtPill("⌫", surface2Color, lineColor, textColor) {
                if (query.isNotEmpty()) onQueryChange(query.dropLast(1))
            }
            YtPill("Clear", surface2Color, lineColor, mutedTextColor) { onQueryChange("") }
            YtPill(title, accentColor, accentColor, Color.White) { onSubmit() }
            YtPill("✕", surface2Color, lineColor, textColor) { onClose() }
        }

        // QWERTY key rows
        for (row in rows) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (key in row) {
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxSize()
                            .clip(RoundedCornerShape(12.dp))
                            .background(surface2Color)
                            .border(1.dp, lineColor, RoundedCornerShape(12.dp))
                            .clickable { if (query.length < 80) onQueryChange(query + key.lowercase()) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(key, color = textColor, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }
        }

        // Bottom Space + Go row
        Row(
            Modifier
                .height(48.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .weight(3f)
                    .fillMaxSize()
                    .clip(RoundedCornerShape(12.dp))
                    .background(surface2Color)
                    .border(1.dp, lineColor, RoundedCornerShape(12.dp))
                    .clickable { if (query.length < 80) onQueryChange("$query ") },
                contentAlignment = Alignment.Center,
            ) {
                Text("SPACE", color = mutedTextColor, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Box(
                Modifier
                    .weight(1.4f)
                    .fillMaxSize()
                    .clip(RoundedCornerShape(12.dp))
                    .background(accentColor)
                    .clickable { onSubmit() },
                contentAlignment = Alignment.Center,
            ) {
                Text("SEARCH", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
            }
        }
    }
}

@Composable
private fun YtPill(
    label: String,
    bg: Color,
    border: Color,
    fg: Color,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createCarYouTubeWebView(
    context: Context,
    isDark: Boolean,
    softwareLayer: Boolean,
    onShowCustom: (View, WebChromeClient.CustomViewCallback) -> Unit,
    onHideCustom: () -> Unit,
): WebView {
    return WebView(context).apply {
        setBackgroundColor(if (isDark) 0xFF0A0C10.toInt() else 0xFFF1F3F7.toInt())
        setLayerType(
            if (softwareLayer) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_HARDWARE,
            null,
        )
        isFocusable = true
        isFocusableInTouchMode = true
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = CHROME_MOBILE_UA
        }
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (url.isEmpty()) return false
                // Convert desktop links to mobile YouTube cleanly & block external app hijack intents.
                if (url.startsWith("intent://") || url.startsWith("vnd.youtube:")) {
                    return true
                }
                if (!BetterAutoYouTubeUrls.isAllowedNavigationUrl(url)) {
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val u = url.orEmpty()
                BetterAutoYouTubeState.updateStatus {
                    it.copy(
                        currentUrl = u.ifBlank { it.currentUrl },
                        title = view?.title?.ifBlank { it.title } ?: it.title,
                        loading = false,
                    )
                }
                view?.evaluateJavascript(JS_KEEP_VISIBLE, null)
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view != null && callback != null) {
                    onShowCustom(view, callback)
                }
            }

            override fun onHideCustomView() {
                onHideCustom()
            }
        }
    }
}

private data class PolledYtState(
    val hasVideo: Boolean,
    val playing: Boolean,
    val currentSec: Double,
    val durationSec: Double,
    val rate: Float,
    val title: String,
)

private fun parsePollResult(raw: String?): PolledYtState? {
    if (raw.isNullOrBlank() || raw == "null") return null
    val cleaned = raw.trim().removeSurrounding("\"").replace("\\\"", "\"").replace("\\\\", "\\")
    val parts = cleaned.split("|", limit = 6)
    if (parts.size < 6) return null
    return PolledYtState(
        hasVideo = parts[0] == "1",
        playing = parts[1] == "1",
        currentSec = parts[2].toDoubleOrNull() ?: 0.0,
        durationSec = parts[3].toDoubleOrNull() ?: 0.0,
        rate = parts[4].toFloatOrNull()?.coerceIn(0.5f, 2.0f) ?: 1.0f,
        title = parts[5],
    )
}

private fun formatYtTime(sec: Double): String {
    val total = sec.toLong().coerceAtLeast(0L)
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

private const val CHROME_MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

private const val JS_KEEP_VISIBLE = """
(function(){
  try {
    Object.defineProperty(document, 'hidden', { configurable: true, get: function(){ return false; } });
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: function(){ return 'visible'; } });
  } catch(e){}
})();
"""

private const val JS_TOGGLE_PLAY = """
(function(){
  var v = document.querySelector('video');
  if(!v) return;
  if(v.paused) { v.play().catch(function(){}); } else { v.pause(); }
})();
"""

private fun JS_SEEK_REL(deltaSec: Int) = """
(function(){
  var v = document.querySelector('video');
  if(!v) return;
  v.currentTime = Math.max(0, (v.currentTime || 0) + ($deltaSec));
})();
"""

private const val JS_NEXT_VIDEO = """
(function(){
  var btn = document.querySelector('.ytp-next-button, button[aria-label*="Next"], a[aria-label*="Next"]');
  if(btn) btn.click();
})();
"""

private const val JS_CYCLE_SPEED = """
(function(){
  var v = document.querySelector('video');
  if(!v) return;
  var speeds = [1.0, 1.25, 1.5, 2.0];
  var idx = speeds.findIndex(function(s){ return Math.abs(s - v.playbackRate) < 0.08; });
  v.playbackRate = speeds[(idx + 1) % speeds.length];
})();
"""

private const val JS_ENTER_FULLSCREEN = """
(function(){
  var btn = document.querySelector('button.fullscreen-icon, button[aria-label*="full screen" i], button[aria-label*="Enter full screen" i]');
  if(btn) { btn.click(); return; }
  var v = document.querySelector('video');
  if(v && v.requestFullscreen) { v.requestFullscreen().catch(function(){}); }
})();
"""

private const val JS_POLL_STATE = """
(function(){
  var v = document.querySelector('video');
  var t = (document.title || '').replace(/\|/g, ' ');
  if(!v) return '0|0|0|0|1|' + t;
  var dur = isFinite(v.duration) ? v.duration : 0;
  var cur = isFinite(v.currentTime) ? v.currentTime : 0;
  var rate = isFinite(v.playbackRate) ? v.playbackRate : 1;
  return '1|' + (v.paused ? '0' : '1') + '|' + cur.toFixed(1) + '|' + dur.toFixed(1) + '|' + rate + '|' + t;
})();
"""
