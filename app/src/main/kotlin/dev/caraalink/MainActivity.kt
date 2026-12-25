package dev.caraalink

import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.caraalink.aa.AaSessionProbe
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.AboutScreen
import dev.caraalink.ui.AdvancedSettingsScreen
import dev.caraalink.ui.HelpScreen
import dev.caraalink.ui.HomeScreen
import dev.caraalink.ui.NearbyCarsScreen
import dev.caraalink.ui.RelayScreen
import dev.caraalink.ui.SettingsScreen
import dev.caraalink.ui.SetupScreen
import dev.caraalink.ui.theme.AaBridgeTheme

enum class Screen { SETUP, HOME, SETTINGS, HELP, ABOUT, NEARBY, RELAY, ADVANCED }

/** The phone app: one Compose activity; also where Android sends the car's USB attach. */
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MainActivity"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastObservedPhase: ConnectionPhase? = null
    private var minimizedForSession = false
    private var lastAttachAccessoryKey: String? = null
    private var lastAttachElapsedMs: Long = 0L

    private val minimizeListener: (ConnectionSnapshot) -> Unit = { snap ->
        mainHandler.post {
            val prev = lastObservedPhase
            lastObservedPhase = snap.phase
            if (snap.phase != ConnectionPhase.STREAMING) {
                if (snap.phase == ConnectionPhase.DISCONNECTED || snap.phase == ConnectionPhase.ERROR) {
                    minimizedForSession = false
                }
            } else if (prev != ConnectionPhase.STREAMING && !minimizedForSession &&
                !isFinishing && !isDestroyed && AppSettings.autoMinimizeOnStream(this)
            ) {
                minimizedForSession = true
                moveTaskToBack(true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        Log.i(TAG, "onCreate: launch intent action=${intent?.action} extras=${intent?.extras}")
        dev.caraalink.diagnostics.CrashMarker.consumeLastCrash(this)?.let { summary ->
            Toast.makeText(this, "Restarted after a crash: $summary", Toast.LENGTH_LONG).show()
        }
        dev.caraalink.update.UpdateChecker.checkIfDue(this)
        maybeAutoStartOnAttach(intent, recreated = savedInstanceState != null)
        maybeStartAaTls(intent)
        val firstScreen = if (AppSettings.setupComplete(this)) Screen.HOME else Screen.SETUP
        setContent {
            AaBridgeTheme {
                var screen by rememberSaveable { mutableStateOf(firstScreen) }
                var fromSettings by rememberSaveable { mutableStateOf(false) }
                var nearbyFrom by rememberSaveable { mutableStateOf(Screen.HOME) }
                var relayFrom by rememberSaveable { mutableStateOf(Screen.HOME) }
                val back = {
                    screen = when {
                        screen == Screen.NEARBY -> nearbyFrom
                        screen == Screen.RELAY -> relayFrom
                        screen == Screen.ADVANCED -> Screen.SETTINGS
                        fromSettings && (screen == Screen.HELP || screen == Screen.ABOUT) -> Screen.SETTINGS
                        else -> Screen.HOME
                    }
                    if (screen == Screen.HOME) fromSettings = false
                }
                val openNearby = { from: Screen -> nearbyFrom = from; screen = Screen.NEARBY }
                val openRelay = { from: Screen -> relayFrom = from; screen = Screen.RELAY }
                BackHandler(enabled = screen != Screen.HOME && screen != Screen.SETUP) { back() }
                AnimatedContent(
                    targetState = screen,
                    transitionSpec = {
                        val goingBack = targetState == Screen.HOME ||
                            ((initialState == Screen.HELP || initialState == Screen.ABOUT || initialState == Screen.ADVANCED || initialState == Screen.RELAY) && targetState == Screen.SETTINGS)
                        if (goingBack) {
                            (slideInHorizontally(tween(220)) { -it / 4 } + fadeIn(tween(220))) togetherWith
                                (slideOutHorizontally(tween(180)) { it / 4 } + fadeOut(tween(180)))
                        } else {
                            (slideInHorizontally(tween(220)) { it / 4 } + fadeIn(tween(220))) togetherWith
                                (slideOutHorizontally(tween(180)) { -it / 4 } + fadeOut(tween(180)))
                        }
                    },
                    label = "screen",
                ) { current ->
                    when (current) {
                        Screen.SETUP -> SetupScreen(onDone = { screen = Screen.HOME }, onOpenNearby = { openNearby(Screen.SETUP) })
                        Screen.HOME -> HomeScreen(
                            onOpenSettings = { screen = Screen.SETTINGS },
                            onOpenNearby = { openNearby(Screen.HOME) },
                            onOpenRelay = { openRelay(Screen.HOME) },
                        )
                        Screen.SETTINGS -> SettingsScreen(
                            onBack = back,
                            onHelp = { fromSettings = true; screen = Screen.HELP },
                            onAbout = { fromSettings = true; screen = Screen.ABOUT },
                            onOpenRelay = { openRelay(Screen.SETTINGS) },
                            onOpenAdvanced = { screen = Screen.ADVANCED },
                        )
                        Screen.RELAY -> RelayScreen(
                            onBack = back,
                            onOpenNearby = { openNearby(Screen.RELAY) },
                        )
                        Screen.ADVANCED -> AdvancedSettingsScreen(onBack = back)
                        Screen.HELP -> HelpScreen(onBack = back, onRunSetup = { fromSettings = false; screen = Screen.SETUP })
                        Screen.ABOUT -> AboutScreen(onBack = back)
                        Screen.NEARBY -> NearbyCarsScreen(onBack = back, onConnecting = { screen = Screen.HOME })
                    }
                }
            }
        }
    }

    private fun maybeStartAaTls(intent: Intent?) {
        val probe = intent?.getStringExtra("aa_probe") ?: return
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            when (probe) {
                "stop" -> AaSessionProbe.active?.stop()
                "session" -> if (AaSessionProbe.active == null) {
                    val cfg = AaSessionProbe.Config(
                        versionMajor = intent.getIntExtra("aa_vmajor", -1).takeIf { it >= 0 },
                        versionMinor = intent.getIntExtra("aa_vminor", -1).takeIf { it >= 0 },
                    )
                    AaSessionProbe(this, cfg).start()
                }
            }
        }
    }

    private fun maybeAutoStartOnAttach(intent: Intent?, recreated: Boolean = false) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (dev.caraalink.ui.isRepeatedAttach(recreated || fromRecents, ConnectionStateHolder.snapshot)) return
        @Suppress("DEPRECATION")
        val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        val key = "${accessory.manufacturer}:${accessory.model}:${accessory.version}"
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == lastAttachAccessoryKey && now - lastAttachElapsedMs < 2_000L) {
            Log.i(TAG, "maybeAutoStartOnAttach: ignoring duplicate attach within 2s ($key)")
            return
        }
        lastAttachAccessoryKey = key
        lastAttachElapsedMs = now
        Log.i(TAG, "maybeAutoStartOnAttach: launched via attach intent, starting car session")
        val serviceIntent = Intent(this, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
        startForegroundService(serviceIntent)
    }

    override fun onStart() {
        super.onStart()
        lastObservedPhase = ConnectionStateHolder.snapshot.phase
        ConnectionStateHolder.addListener(minimizeListener)
        if (AppSettings.autoSearchWireless(this) &&
            AppSettings.deviceRole(this) == AppSettings.DeviceRole.NORMAL &&
            AppSettings.wirelessMode(this) == AppSettings.WirelessMode.CARBITLINK_P2P
        ) {
            val canScan = checkSelfPermission(dev.caraalink.ui.NEARBY_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (canScan && dev.caraalink.ui.shouldAutoConnect(ConnectionStateHolder.snapshot, AppSettings.wirelessCar(this) != null)) {
                dev.caraalink.ui.startWireless(this)
            }
        }
    }

    override fun onStop() {
        ConnectionStateHolder.removeListener(minimizeListener)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(TAG, "onNewIntent: action=${intent.action}")
        maybeAutoStartOnAttach(intent)
        maybeStartAaTls(intent)
    }
}
