package dev.caraalink

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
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
import dev.caraalink.betterauto.BetterAutoSettingsScreen
import dev.caraalink.obd.ObdScreen
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.AboutScreen
import dev.caraalink.ui.AdvancedSettingsScreen
import dev.caraalink.ui.CarProfilesScreen
import dev.caraalink.ui.HelpScreen
import dev.caraalink.ui.HomeScreen
import dev.caraalink.ui.NearbyCarsScreen
import dev.caraalink.ui.RelayScreen
import dev.caraalink.ui.SettingsScreen
import dev.caraalink.ui.SetupScreen
import dev.caraalink.ui.theme.AaBridgeTheme

enum class Screen { SETUP, HOME, SETTINGS, HELP, ABOUT, NEARBY, RELAY, ADVANCED, BETTERAUTO, OBD, PROFILES }

/** The phone app: one Compose activity; also where Android sends the car's USB attach. */
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MainActivity"
        const val ACTION_USB_PERMISSION = "io.github.fluxolo.rustaabridge.USB_PERMISSION"

        private fun isSupportedCarAccessory(acc: UsbAccessory): Boolean {
            val m = acc.manufacturer.orEmpty()
            val model = acc.model.orEmpty()
            return m.equals("Neusoft", ignoreCase = true) ||
                m.equals("Carbit", ignoreCase = true) ||
                model.contains("QDrive", ignoreCase = true) ||
                model.contains("Carbit", ignoreCase = true)
        }

        /**
         * Actively probes [UsbManager.getAccessoryList] for an already-attached car head unit.
         * Covers missed `ACTION_USB_ACCESSORY_ATTACHED` intents (e.g., plugged in while app was
         * in Pocket mode, after a Force Reset, or after an APK upgrade changed the launcher label).
         * Returns true if a car accessory was found (either started immediately or permission asked).
         */
        fun probeAttachedUsbAccessory(context: Context, acceptAny: Boolean = false): Boolean {
            val usb = context.getSystemService(UsbManager::class.java) ?: return false
            val list = runCatching { usb.accessoryList }.getOrNull().orEmpty()
            if (list.isEmpty()) return false
            val acc = list.firstOrNull { isSupportedCarAccessory(it) }
                ?: (if (acceptAny) list.firstOrNull() else null)
                ?: return false
            if (usb.hasPermission(acc)) {
                Log.i(TAG, "probeAttachedUsbAccessory: starting session for permitted ${acc.manufacturer}/${acc.model}")
                val svc = Intent(context, UsbLinkForegroundService::class.java)
                    .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
                    .putExtra(UsbManager.EXTRA_ACCESSORY, acc)
                runCatching { context.startForegroundService(svc) }
                    .onFailure { Log.w(TAG, "startForegroundService failed during USB probe", it) }
            } else {
                Log.i(TAG, "probeAttachedUsbAccessory: requesting USB permission for ${acc.manufacturer}/${acc.model}")
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(
                    context,
                    0,
                    Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                    flags,
                )
                runCatching { usb.requestPermission(acc, pi) }
                    .onFailure { Log.w(TAG, "requestPermission failed", it) }
            }
            return true
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastObservedPhase: ConnectionPhase? = null
    private var minimizedForSession = false
    private var lastAttachAccessoryKey: String? = null
    private var lastAttachElapsedMs: Long = 0L

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            @Suppress("DEPRECATION")
            val acc = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)
                ?: getSystemService(UsbManager::class.java)?.accessoryList?.firstOrNull()
            Log.i(TAG, "USB permission result granted=$granted acc=${acc?.manufacturer}/${acc?.model}")
            if (granted && acc != null) {
                val svc = Intent(context, UsbLinkForegroundService::class.java)
                    .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
                    .putExtra(UsbManager.EXTRA_ACCESSORY, acc)
                runCatching { context.startForegroundService(svc) }
            }
        }
    }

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
        dev.caraalink.diagnostics.DriveHealthStore.ensureLoaded(this)
        dev.caraalink.update.UpdateChecker.checkIfDue(this)
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        maybeAutoStartOnAttach(intent, recreated = savedInstanceState != null)
        maybeStartAaTls(intent)
        maybeHandleSharedYouTubeIntent(intent)
        val firstScreen = if (AppSettings.setupComplete(this)) Screen.HOME else Screen.SETUP
        setContent {
            AaBridgeTheme {
                var screen by rememberSaveable { mutableStateOf(firstScreen) }
                var fromSettings by rememberSaveable { mutableStateOf(false) }
                var nearbyFrom by rememberSaveable { mutableStateOf(Screen.HOME) }
                var relayFrom by rememberSaveable { mutableStateOf(Screen.HOME) }
                var betterAutoFrom by rememberSaveable { mutableStateOf(Screen.HOME) }
                val back = {
                    screen = when {
                        screen == Screen.NEARBY -> nearbyFrom
                        screen == Screen.RELAY -> relayFrom
                        screen == Screen.BETTERAUTO -> betterAutoFrom
                        screen == Screen.ADVANCED || screen == Screen.OBD || screen == Screen.PROFILES -> Screen.SETTINGS
                        fromSettings && (screen == Screen.HELP || screen == Screen.ABOUT) -> Screen.SETTINGS
                        else -> Screen.HOME
                    }
                    if (screen == Screen.HOME) fromSettings = false
                }
                val openNearby = { from: Screen -> nearbyFrom = from; screen = Screen.NEARBY }
                val openRelay = { from: Screen -> relayFrom = from; screen = Screen.RELAY }
                val openBetterAuto = { from: Screen -> betterAutoFrom = from; screen = Screen.BETTERAUTO }
                BackHandler(enabled = screen != Screen.HOME && screen != Screen.SETUP) { back() }
                AnimatedContent(
                    targetState = screen,
                    transitionSpec = {
                        val goingBack = targetState == Screen.HOME ||
                            ((initialState == Screen.HELP || initialState == Screen.ABOUT || initialState == Screen.ADVANCED || initialState == Screen.RELAY || initialState == Screen.BETTERAUTO || initialState == Screen.OBD || initialState == Screen.PROFILES) && targetState == Screen.SETTINGS)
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
                            onOpenBetterAuto = { openBetterAuto(Screen.HOME) },
                        )
                        Screen.SETTINGS -> SettingsScreen(
                            onBack = back,
                            onHelp = { fromSettings = true; screen = Screen.HELP },
                            onAbout = { fromSettings = true; screen = Screen.ABOUT },
                            onOpenRelay = { openRelay(Screen.SETTINGS) },
                            onOpenAdvanced = { screen = Screen.ADVANCED },
                            onOpenBetterAuto = { openBetterAuto(Screen.SETTINGS) },
                            onOpenObd = { screen = Screen.OBD },
                            onOpenProfiles = { screen = Screen.PROFILES },
                        )
                        Screen.RELAY -> RelayScreen(
                            onBack = back,
                            onOpenNearby = { openNearby(Screen.RELAY) },
                        )
                        Screen.BETTERAUTO -> BetterAutoSettingsScreen(onBack = back)
                        Screen.OBD -> ObdScreen(onBack = back)
                        Screen.PROFILES -> CarProfilesScreen(onBack = back)
                        Screen.ADVANCED -> AdvancedSettingsScreen(onBack = back)
                        Screen.HELP -> HelpScreen(onBack = back, onRunSetup = { fromSettings = false; screen = Screen.SETUP })
                        Screen.ABOUT -> AboutScreen(onBack = back)
                        Screen.NEARBY -> NearbyCarsScreen(onBack = back, onConnecting = { screen = Screen.HOME })
                    }
                }
            }
        }
    }

    private fun maybeHandleSharedYouTubeIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (shared.isEmpty()) return
        if (dev.caraalink.betterauto.BetterAutoYouTubeState.openSharedLink(shared)) {
            Toast.makeText(this, getString(R.string.yt_shared_sent_toast), Toast.LENGTH_LONG).show()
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
        val snap = ConnectionStateHolder.snapshot
        if (snap.link != dev.caraalink.connection.CarLink.CABLE ||
            (snap.phase != ConnectionPhase.ATTACHED && snap.phase != ConnectionPhase.STREAMING)
        ) {
            // If the phone is already plugged into a car head unit, pick it up immediately
            // even when Android did not re-send ACTION_USB_ACCESSORY_ATTACHED.
            if (AppSettings.deviceRole(this) != AppSettings.DeviceRole.POCKET_PHONE) {
                probeAttachedUsbAccessory(this, acceptAny = false)
            }
        }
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

    override fun onDestroy() {
        runCatching { unregisterReceiver(usbPermissionReceiver) }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.i(TAG, "onNewIntent: action=${intent.action}")
        maybeAutoStartOnAttach(intent)
        maybeHandleSharedYouTubeIntent(intent)
        if (intent.action == Intent.ACTION_MAIN &&
            AppSettings.deviceRole(this) != AppSettings.DeviceRole.POCKET_PHONE
        ) {
            val snap = ConnectionStateHolder.snapshot
            if (snap.phase != ConnectionPhase.ATTACHED && snap.phase != ConnectionPhase.STREAMING) {
                probeAttachedUsbAccessory(this, acceptAny = false)
            }
        }
        maybeStartAaTls(intent)
    }
}
