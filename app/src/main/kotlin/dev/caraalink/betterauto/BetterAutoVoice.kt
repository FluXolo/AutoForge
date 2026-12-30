package dev.caraalink.betterauto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

sealed interface BetterAutoVoiceCommand {
    data class Navigate(val query: String) : BetterAutoVoiceCommand
    data object StopNavigation : BetterAutoVoiceCommand
    data class PlayYouTube(val query: String) : BetterAutoVoiceCommand
    data class Call(val target: String) : BetterAutoVoiceCommand
    data class Media(val action: MediaAction) : BetterAutoVoiceCommand
    data class OpenTab(val tab: BetterAutoTab) : BetterAutoVoiceCommand
    data object ReadMessages : BetterAutoVoiceCommand
    data class QuietMode(val enabled: Boolean) : BetterAutoVoiceCommand
    data class Unknown(val rawText: String) : BetterAutoVoiceCommand

    enum class MediaAction { PLAY, PAUSE, NEXT, PREVIOUS }
}

/**
 * Pure-JVM natural voice command parser for BetterAuto Cockpit.
 * Recognizes navigation, YouTube search, calls, media playback, section switching,
 * message readout, and quiet mode commands.
 */
object BetterAutoCommandParser {

    private val NAV_PREFIXES = listOf(
        "navigate to ",
        "take me to ",
        "directions to ",
        "drive me to ",
        "drive to ",
        "route to ",
        "go to ",
        "head to ",
        "set destination to ",
        "destination ",
    )

    private val YT_PREFIXES = listOf(
        "youtube ",
        "open youtube ",
        "search youtube for ",
        "search youtube ",
        "watch ",
    )

    private val CALL_PREFIXES = listOf(
        "call ",
        "dial ",
        "phone ",
        "ring ",
    )

    fun parse(rawInput: String): BetterAutoVoiceCommand {
        val raw = rawInput.trim()
        val text = raw.lowercase(Locale.ROOT)
            .replace(Regex("[.,!?]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isEmpty()) return BetterAutoVoiceCommand.Unknown("")

        // Stop navigation
        if (text in setOf("stop navigation", "end navigation", "cancel navigation", "cancel route", "stop route")) {
            return BetterAutoVoiceCommand.StopNavigation
        }

        // Quiet mode
        if (text in setOf("quiet mode on", "enable quiet mode", "mute notifications", "do not disturb")) {
            return BetterAutoVoiceCommand.QuietMode(true)
        }
        if (text in setOf("quiet mode off", "disable quiet mode", "unmute notifications")) {
            return BetterAutoVoiceCommand.QuietMode(false)
        }

        // Read messages
        if (text in setOf("read messages", "read my messages", "read notifications", "any messages")) {
            return BetterAutoVoiceCommand.ReadMessages
        }

        // "play <query> on youtube"
        val playOnYt = Regex("^play (.+) on youtube$").find(text)
        if (playOnYt != null) {
            val q = playOnYt.groupValues[1].trim()
            if (q.isNotEmpty()) return BetterAutoVoiceCommand.PlayYouTube(q)
        }

        // YouTube prefixes
        for (p in YT_PREFIXES) {
            if (text.startsWith(p)) {
                val q = text.removePrefix(p).trim()
                if (q.isNotEmpty()) return BetterAutoVoiceCommand.PlayYouTube(q)
            }
        }

        // Media transport controls
        when (text) {
            "play", "resume", "play music", "resume music" ->
                return BetterAutoVoiceCommand.Media(BetterAutoVoiceCommand.MediaAction.PLAY)
            "pause", "stop music", "pause music", "stop playing" ->
                return BetterAutoVoiceCommand.Media(BetterAutoVoiceCommand.MediaAction.PAUSE)
            "next", "next song", "next track", "skip", "skip song" ->
                return BetterAutoVoiceCommand.Media(BetterAutoVoiceCommand.MediaAction.NEXT)
            "previous", "previous song", "previous track", "go back", "last song" ->
                return BetterAutoVoiceCommand.Media(BetterAutoVoiceCommand.MediaAction.PREVIOUS)
        }

        // Navigation prefixes
        for (p in NAV_PREFIXES) {
            if (text.startsWith(p)) {
                val place = raw.substring(p.length.coerceAtMost(raw.length)).trim()
                if (place.isNotEmpty()) return BetterAutoVoiceCommand.Navigate(place)
            }
        }

        // Call / Dial
        for (p in CALL_PREFIXES) {
            if (text.startsWith(p)) {
                val target = raw.substring(p.length.coerceAtMost(raw.length)).trim()
                if (target.isNotEmpty()) return BetterAutoVoiceCommand.Call(target)
            }
        }

        // Tab switching ("open music", "show map", "youtube", "home", etc.)
        val cleanedTab = text.removePrefix("open ").removePrefix("show ").removePrefix("switch to ").trim()
        val tab = when (cleanedTab) {
            "home", "dashboard" -> BetterAutoTab.HOME
            "music", "media", "player" -> BetterAutoTab.MUSIC
            "map", "maps", "navigation", "trip" -> BetterAutoTab.MAP_TRIP
            "youtube", "video", "videos" -> BetterAutoTab.YOUTUBE
            "phone", "contacts", "keypad", "dialer" -> BetterAutoTab.PHONE
            "notifications", "messages" -> BetterAutoTab.NOTIFICATIONS
            "vehicle", "car", "vitals", "obd", "diagnostics" -> BetterAutoTab.VITALS
            else -> null
        }
        if (tab != null) return BetterAutoVoiceCommand.OpenTab(tab)

        return BetterAutoVoiceCommand.Unknown(raw)
    }
}

data class VoiceUiState(
    val visible: Boolean = false,
    val listening: Boolean = false,
    val transcript: String = "",
    val statusText: String = "",
)

/**
 * In-car Voice Assistant backed by Android's [SpeechRecognizer] + [BetterAutoCommandParser]
 * + [BetterAutoNavigator] TTS readout.
 */
object BetterAutoVoiceAssistant {

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val _uiState = MutableStateFlow(VoiceUiState())
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()

    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var replyTargetItem: CarNotifItem? = null

    fun startListening(context: Context, dictateReplyFor: CarNotifItem? = null) {
        val app = context.applicationContext
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            BetterAutoState.showBanner("Grant Microphone permission in AutoForge for Voice Commands")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(app)) {
            BetterAutoState.showBanner("Speech recognition service not available on this phone")
            return
        }
        replyTargetItem = dictateReplyFor
        main.post {
            stopInternal()
            val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(app) }.getOrNull()
            if (sr == null) {
                BetterAutoState.showBanner("Could not start voice recognizer")
                return@post
            }
            recognizer = sr
            _uiState.value = VoiceUiState(
                visible = true,
                listening = true,
                transcript = "",
                statusText = if (dictateReplyFor != null) {
                    "Dictate reply to ${dictateReplyFor.sender}..."
                } else {
                    "Listening... Try \"Navigate to...\", \"YouTube...\", \"Call...\""
                },
            )
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    _uiState.value = _uiState.value.copy(listening = false, statusText = "Processing...")
                }

                override fun onError(error: Int) {
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error"
                        else -> "Voice error ($error)"
                    }
                    _uiState.value = _uiState.value.copy(listening = false, statusText = msg)
                    main.postDelayed({ dismiss() }, 1_800L)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (partial.isNotBlank()) {
                        _uiState.value = _uiState.value.copy(transcript = partial)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty().trim()
                    _uiState.value = _uiState.value.copy(listening = false, transcript = spoken)
                    val targetNotif = replyTargetItem
                    replyTargetItem = null
                    if (targetNotif != null && spoken.isNotEmpty()) {
                        BetterAutoState.sendQuickReply(app, targetNotif, spoken)
                        _uiState.value = _uiState.value.copy(statusText = "Sent reply to ${targetNotif.sender}")
                        main.postDelayed({ dismiss() }, 1_400L)
                        return
                    }
                    val status = executeCommand(app, BetterAutoCommandParser.parse(spoken))
                    _uiState.value = _uiState.value.copy(statusText = status)
                    main.postDelayed({ dismiss() }, 1_600L)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            runCatching { sr.startListening(intent) }.onFailure {
                _uiState.value = VoiceUiState(visible = false)
                BetterAutoState.showBanner("Voice recognition failed to start")
            }
        }
    }

    fun dismiss() {
        replyTargetItem = null
        main.post {
            stopInternal()
            _uiState.value = VoiceUiState(visible = false)
        }
    }

    private fun stopInternal() {
        recognizer?.let { sr ->
            runCatching { sr.cancel() }
            runCatching { sr.destroy() }
        }
        recognizer = null
    }

    private fun executeCommand(context: Context, cmd: BetterAutoVoiceCommand): String {
        return when (cmd) {
            is BetterAutoVoiceCommand.Navigate -> {
                val trip = BetterAutoState.trip.value
                BetterAutoState.selectTab(BetterAutoTab.MAP_TRIP)
                BetterAutoNavigator.searchPlaces(
                    context,
                    cmd.query,
                    if (trip.hasFix) trip.latitude else null,
                    if (trip.hasFix) trip.longitude else null,
                )
                "Searching map for \"${cmd.query}\""
            }
            BetterAutoVoiceCommand.StopNavigation -> {
                BetterAutoNavigator.stopNavigation()
                "Navigation ended"
            }
            is BetterAutoVoiceCommand.PlayYouTube -> {
                BetterAutoYouTubeState.search(cmd.query)
                BetterAutoState.selectTab(BetterAutoTab.YOUTUBE)
                "Searching YouTube for \"${cmd.query}\""
            }
            is BetterAutoVoiceCommand.Call -> {
                val digits = cmd.target.filter { it.isDigit() || it == '+' }
                if (digits.length >= 3) {
                    BetterAutoState.dialNumber(context, digits)
                    "Dialing $digits"
                } else {
                    val match = BetterAutoPhoneBook.findBestContact(context, cmd.target)
                    if (match != null) {
                        BetterAutoState.dialNumber(context, match.number)
                        "Calling ${match.name}"
                    } else {
                        BetterAutoState.selectTab(BetterAutoTab.PHONE)
                        "No contact matched \"${cmd.target}\""
                    }
                }
            }
            is BetterAutoVoiceCommand.Media -> {
                when (cmd.action) {
                    BetterAutoVoiceCommand.MediaAction.PLAY,
                    BetterAutoVoiceCommand.MediaAction.PAUSE -> BetterAutoState.mediaPlayPause(context)
                    BetterAutoVoiceCommand.MediaAction.NEXT -> BetterAutoState.mediaNext(context)
                    BetterAutoVoiceCommand.MediaAction.PREVIOUS -> BetterAutoState.mediaPrevious(context)
                }
                "Media: ${cmd.action.name.lowercase()}"
            }
            is BetterAutoVoiceCommand.OpenTab -> {
                BetterAutoState.selectTab(cmd.tab)
                "Opening ${cmd.tab.name.lowercase().replace('_', ' ')}"
            }
            BetterAutoVoiceCommand.ReadMessages -> {
                val items = BetterAutoState.notifications.value
                BetterAutoNavigator.ensureInitialized(context)
                if (items.isEmpty()) {
                    BetterAutoNavigator.speakPrompt(context, "You have no new messages.")
                    "No unread messages"
                } else {
                    val summary = items.take(3).joinToString(". ") { "${it.sender} says: ${it.text}" }
                    BetterAutoNavigator.speakPrompt(context, summary)
                    "Reading ${items.size.coerceAtMost(3)} message(s)"
                }
            }
            is BetterAutoVoiceCommand.QuietMode -> {
                BetterAutoState.setQuietMode(context, cmd.enabled)
                if (cmd.enabled) "Quiet mode enabled" else "Quiet mode disabled"
            }
            is BetterAutoVoiceCommand.Unknown -> {
                if (cmd.rawText.isBlank()) "Didn't catch that" else "Unknown command: ${cmd.rawText}"
            }
        }
    }
}
