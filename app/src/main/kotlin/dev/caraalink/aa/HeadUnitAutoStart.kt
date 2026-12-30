package dev.caraalink.aa

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Starts Android Auto's developer head unit server (or BetterAuto companion TCP server)
 * silently in the background when a car connects and stops it after disconnect.
 *
 * v3.5.0 Silent Background Engine:
 * - Tier 1 (Single-command `am`): `/system/bin/am start-foreground-service --user <u0> -n ...`
 *   (no invalid `-W` flag; works in ~150 ms when Shizuku runs as root `uid=0` or when exported).
 * - Tier 2 (Invisible off-screen Virtual Display via `/system/bin/app_process` -> [HeadUnitShellWorker]):
 *   Creates a private off-screen virtual display (`VirtualDeviceManager` with `LOCK_STATE_ALWAYS_UNLOCKED`
 *   on Android 14–17, or trusted `DisplayManager` virtual display on Android 10–13), starts Android Auto
 *   Settings strictly on that hidden display, clicks "Start head unit server" in-process via `UiAutomation`,
 *   and destroys the display. Zero popups, zero screen flashes, never interrupts WhatsApp/apps, and works
 *   even while the phone is locked in your pocket!
 * - Tier 3 (Legacy display-0 UI tap): disabled by default (`shizukuSilentOnly = true`), only used if
 *   explicitly enabled by the user in Settings.
 * - Stop: single-command `am stop-service --user <u0> -n ...` (root) or direct `am force-stop --user <u0>`
 *   (~120 ms, 100% silent in the background).
 *
 * Every command uses fixed allowlisted system binaries executed directly via Shizuku without `/system/bin/sh`.
 */
object HeadUnitAutoStart {
    const val AA_PACKAGE = "com.google.android.projection.gearhead"
    const val BETTERAUTO_PACKAGE = "com.simoneluconi.betterauto"
    private const val SERVICE_SIMPLE_NAME = "DeveloperHeadUnitNetworkService"
    const val DEFAULT_SERVICE_CLASS =
        "com.google.android.projection.gearhead.companion.DeveloperHeadUnitNetworkService"
    private const val BETTERAUTO_SERVICE_CLASS =
        "com.simoneluconi.betterauto.AapService"
    private const val BETTERAUTO_ACTION_LISTEN_TCP =
        "com.simoneluconi.betterauto.ACTION_LISTEN_TCP"
    private val CLASS_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_$]*)+$")
    const val PERMISSION_REQUEST_CODE = 6767
    private const val COMMAND_TIMEOUT_MS = 10_000L
    private const val WORKER_TIMEOUT_MS = 16_000L
    private const val LISTEN_WAIT_MS = 6_000L
    private const val MAX_OUTPUT = 1_000_000
    private const val SHIZUKU_WAIT_MS = 8_000L
    private const val INSTALL_TIMEOUT_MS = 180_000L
    private const val MAX_REOPENS = 2
    private const val PER_USER_RANGE = 100_000

    enum class Status { OFF, NO_ANDROID_AUTO, SHIZUKU_NOT_RUNNING, SHIZUKU_TOO_OLD, NEEDS_PERMISSION, READY }

    data class ToggleResult(val running: Boolean, val ok: Boolean, val detail: String)

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val sessions = Collections.synchronizedSet(HashSet<Any>())
    @Volatile private var pendingStop: Runnable? = null
    @Volatile private var unlockReceiver: BroadcastReceiver? = null
    @Volatile private var amStartBlockedForUid: Boolean = false
    @Volatile private var amStopBlockedForUid: Boolean = false
    @Volatile var lastMethod: String = ""
        private set
    @Volatile var isTransitioning: Boolean = false
        private set
    private val running = Any()

    private fun currentUserId(): Int = (Process.myUid() / PER_USER_RANGE).coerceIn(0, 999)

    fun enabled(context: Context): Boolean = AppSettings.shizukuAutoStart(context)

    fun isShizukuReady(): Boolean = shizukuReady()

    fun shizukuUid(): Int? = if (shizukuReady()) runCatching { Shizuku.getUid() }.getOrNull() else null

    fun status(context: Context): Status = when {
        !enabled(context) -> Status.OFF
        !aaInstalled(context) -> Status.NO_ANDROID_AUTO
        !shizukuAlive() -> Status.SHIZUKU_NOT_RUNNING
        Shizuku.isPreV11() -> Status.SHIZUKU_TOO_OLD
        !shizukuGranted() -> Status.NEEDS_PERMISSION
        else -> Status.READY
    }

    fun requestPermission(): Boolean {
        if (!shizukuAlive() || Shizuku.isPreV11() || shizukuGranted()) return false
        return runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }.isSuccess
    }

    fun start(context: Context, fromPrewarm: Boolean = false, preferDm: Boolean = false): Boolean {
        cancelStop()
        if (!enabled(context)) return false
        if (AndroidAutoServer.isRunning()) {
            lastMethod = "Already running"
            return true
        }
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "hu-autostart")
        if (!waitForShizuku()) {
            log.log("Shizuku not ready (${status(app)}) -- leaving server to driver")
            return false
        }
        isTransitioning = true
        try {
            val uid = runCatching { Shizuku.getUid() }.getOrNull()
            log.log("Shizuku uid=$uid user=${currentUserId()} fromPrewarm=$fromPrewarm preferDm=$preferDm silentOnly=${AppSettings.shizukuSilentOnly(app)}")

            // Tier 1: Direct single-command `am start-foreground-service --user <u0> -n ...` (~150 ms).
            if (startServiceDirect(app, log)) return true

            // Tier 2: 100% silent off-screen Virtual Display worker (`HeadUnitShellWorker`).
            // Works even while the phone is locked (Android 14+ VDM LOCK_STATE_ALWAYS_UNLOCKED)
            // and NEVER opens anything on the user's physical phone screen!
            if (startViaSilentWorker(app, log, preferDm = preferDm)) return true

            // Tier 3 (Legacy screen-tap fallback): ONLY if the user explicitly turned off Silent-Only mode.
            if (AppSettings.shizukuSilentOnly(app)) {
                log.log("silent-only mode active -- refusing to pop up AA Settings on display 0")
                return AndroidAutoServer.isRunning()
            }
            if (locked(app)) {
                log.log("phone locked -- will start head unit server once unlocked")
                main.post { startAfterUnlock(app) }
                return false
            }
            if (fromPrewarm && uid != 0) {
                val activePkg = detectActiveUserAppPackage()
                if (activePkg != null) {
                    log.log("BT prewarm deferred -- user actively using $activePkg (will start on USB plug-in)")
                    return false
                }
            }
            return startByTapping(app, log)
        } finally {
            isTransitioning = false
        }
    }

    /**
     * Self-heals a wedged/zombie Android Auto Head Unit Server (listening on 127.0.0.1:5277
     * but ignoring `VERSION_REQUEST`) completely silently in the background via Shizuku:
     * 1. `am force-stop --user <u0> com.google.android.projection.gearhead` (~190 ms)
     * 2. Waits passively for port 5277 to close + 350 ms settle
     * 3. Starts a fresh head unit server (switching to DisplayManager off-screen display
     *    if VDM was the previous method, or direct `am` on root).
     */
    fun restartCleanly(context: Context, preferDm: Boolean = false): Boolean = synchronized(running) {
        cancelStop()
        val app = context.applicationContext
        if (!aaInstalled(app) || !waitForShizuku()) return@synchronized false
        val log = DiagnosticLogger(app, "hu-autostart")
        val useDm = preferDm || lastMethod.contains("VDM", ignoreCase = true)
        log.log("self-heal restartCleanly: stopping wedged AA server (prevMethod='$lastMethod', useDm=$useDm)")
        isTransitioning = true
        try {
            stopServiceOrForceStop(app, log)
            Thread.sleep(350L)
            val ok = startServiceDirect(app, log) ||
                startViaSilentWorker(app, log, preferDm = useDm) ||
                (!AppSettings.shizukuSilentOnly(app) && !locked(app) && tapStart(app, log))
            val up = ok || AndroidAutoServer.isRunning()
            log.log("self-heal restartCleanly result: up=$up method='$lastMethod'")
            up
        } finally {
            isTransitioning = false
        }
    }

    /** Returns the foreground user app package if the driver is actively in a non-launcher app. */
    private fun detectActiveUserAppPackage(): String? {
        val out = run(Cmd.focusedWindow())
        val match = Regex("mCurrentFocus=Window\\{[^}]*\\s+u\\d+\\s+([A-Za-z0-9_.]+)/").find(out)
            ?: Regex("mFocusedApp=ActivityRecord\\{[^}]*\\s+u\\d+\\s+([A-Za-z0-9_.]+)/").find(out)
            ?: return null
        val pkg = match.groupValues[1]
        val lower = pkg.lowercase()
        val benign = lower == AA_PACKAGE ||
            lower == "io.github.fluxolo.rustaabridge" ||
            lower == "com.android.systemui" ||
            lower.contains("launcher") ||
            lower.contains("trebuchet") ||
            lower == "android"
        return if (benign) null else pkg
    }

    /** One-tap manual start from Home or Quick Settings Tile (works even if auto-start is off). */
    fun startManual(context: Context): ToggleResult {
        cancelStop()
        if (AndroidAutoServer.isRunning()) {
            lastMethod = "Already running"
            return ToggleResult(running = true, ok = true, detail = "Already running")
        }
        val app = context.applicationContext
        if (!aaInstalled(app)) {
            return ToggleResult(running = false, ok = false, detail = "Android Auto not installed")
        }
        if (!shizukuReady()) {
            return ToggleResult(running = false, ok = false, detail = "Shizuku not ready")
        }
        val log = DiagnosticLogger(app, "hu-autostart")
        log.log("manual start requested (uid=${runCatching { Shizuku.getUid() }.getOrNull()} silentOnly=${AppSettings.shizukuSilentOnly(app)})")
        isTransitioning = true
        val ok = try {
            startServiceDirect(app, log) ||
                startViaSilentWorker(app, log) ||
                (!AppSettings.shizukuSilentOnly(app) && !locked(app) && startByTapping(app, log))
        } finally {
            isTransitioning = false
        }
        val up = AndroidAutoServer.isRunning()
        val detail = when {
            up && lastMethod.isNotBlank() -> "Started silently ($lastMethod)"
            up -> "Head unit server started"
            AppSettings.shizukuSilentOnly(app) ->
                "Silent background start blocked by Android (uid=2000). Use BetterAuto Cockpit or disable 'Silent only' in Settings."
            else -> "Could not start server automatically"
        }
        return ToggleResult(running = up, ok = ok || up, detail = detail)
    }

    /** One-tap manual stop from Home or Quick Settings Tile (works even if auto-start is off). */
    fun stopManual(context: Context): ToggleResult {
        cancelStop()
        val app = context.applicationContext
        if (!AndroidAutoServer.isRunning()) {
            lastMethod = "Already stopped"
            return ToggleResult(running = false, ok = true, detail = "Already stopped")
        }
        if (!shizukuReady()) {
            return ToggleResult(running = true, ok = false, detail = "Shizuku not ready")
        }
        val log = DiagnosticLogger(app, "hu-autostart")
        isTransitioning = true
        val stopped = try {
            stopServiceOrForceStop(app, log)
        } finally {
            isTransitioning = false
        }
        return ToggleResult(
            running = !stopped,
            ok = stopped,
            detail = if (stopped) "Stopped silently ($lastMethod)" else "Server still listening",
        )
    }

    /** Starts the standalone BetterAuto companion app's TCP AAP listener (port 5277) via Shizuku. */
    fun startBetterAutoCompanion(context: Context): Boolean {
        val app = context.applicationContext
        if (AndroidAutoServer.isRunning()) {
            lastMethod = "BetterAuto already listening"
            return true
        }
        if (!waitForShizuku()) return false
        val log = DiagnosticLogger(app, "hu-autostart")
        val out = run(Cmd.startBetterAutoListenTcp(currentUserId())).trim()
        log.log("BetterAuto am start-foreground-service -> ${out.take(200)}")
        if (waitForServer(2_500L)) {
            lastMethod = "BetterAuto TCP listener"
            return true
        }
        return false
    }

    /** Stops the standalone BetterAuto companion app via Shizuku force-stop. */
    fun stopBetterAutoCompanion(context: Context): Boolean {
        if (!shizukuReady()) return false
        val log = DiagnosticLogger(context.applicationContext, "hu-autostart")
        val out = run(Cmd.forceStopPackage(currentUserId(), BETTERAUTO_PACKAGE)).trim()
        log.log("BetterAuto force-stop -> $out")
        return true
    }

    /**
     * Enables or disables either `com.google.android.projection.gearhead` or
     * `com.simoneluconi.betterauto` via allowlisted `pm enable` / `pm disable-user`
     * (replicates BetterAuto's `scripts/toggle-aa.ps1` safely without a shell).
     */
    fun setProjectionAppEnabled(context: Context, packageName: String, enable: Boolean): Boolean {
        if (packageName != AA_PACKAGE && packageName != BETTERAUTO_PACKAGE) return false
        if (!shizukuReady()) return false
        val log = DiagnosticLogger(context.applicationContext, "hu-autostart")
        val cmd = if (enable) Cmd.pmEnable(currentUserId(), packageName) else Cmd.pmDisableUser(currentUserId(), packageName)
        val out = run(cmd).trim()
        log.log("pm ${if (enable) "enable" else "disable-user"} $packageName -> ${out.take(180)}")
        return !out.contains("Exception", ignoreCase = true) && !out.contains("failed", ignoreCase = true)
    }

    private fun waitForShizuku(): Boolean {
        if (shizukuReady()) return true
        val until = System.currentTimeMillis() + SHIZUKU_WAIT_MS
        while (!shizukuAlive() && System.currentTimeMillis() < until) Thread.sleep(200)
        return shizukuReady()
    }

    /**
     * Tier 1: Single-command direct `am start-foreground-service --user <u0> -n <component>`
     * (and `am startservice` fallback). Succeeds in ~150 ms when Shizuku has root (`uid=0`)
     * or on Android Auto builds that export the service.
     */
    private fun startServiceDirect(context: Context, log: DiagnosticLogger): Boolean {
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        if (amStartBlockedForUid && uid != 0) {
            log.log("skipping direct am start (cached not-exported for uid=$uid)")
            return false
        }
        val service = component(context) ?: return false
        val userId = currentUserId()
        val attempts = listOf(
            "start-foreground-service" to Cmd.startForegroundService(userId, service),
            "startservice" to Cmd.startService(userId, service),
        )
        for ((label, cmd) in attempts) {
            val out = run(cmd).trim()
            log.log("am $label -> $out")
            val hardRejected = out.contains("Permission Denial", ignoreCase = true) ||
                out.contains("not exported", ignoreCase = true) ||
                out.contains("does not exist", ignoreCase = true)
            if (hardRejected) {
                if (uid != 0 && out.contains("not exported", ignoreCase = true)) {
                    amStartBlockedForUid = true
                }
                break
            }
            if (waitForServer(1_400L)) {
                lastMethod = "Direct am command"
                log.log("server listening ($label)")
                return true
            }
        }
        return false
    }

    /**
     * Tier 2: Launches [HeadUnitShellWorker] as a single Shizuku `app_process` command that
     * creates an invisible off-screen Virtual Display (`displayId != 0`), starts Android Auto
     * Settings strictly there, clicks "Start head unit server" via in-process `UiAutomation`,
     * and destroys the virtual display — zero flashes or interruptions on display 0!
     */
    private fun startViaSilentWorker(
        context: Context,
        log: DiagnosticLogger,
        preferDm: Boolean = false,
    ): Boolean = synchronized(running) {
        if (AndroidAutoServer.isRunning()) {
            lastMethod = "Already running"
            return true
        }
        if (!waitForShizuku()) return false
        val apkPath = context.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() && File(it).exists() }
            ?: return false
        val service = component(context) ?: ComponentName(AA_PACKAGE, DEFAULT_SERVICE_CLASS)
        val userId = currentUserId()
        val skipDirectAm = amStartBlockedForUid && runCatching { Shizuku.getUid() }.getOrDefault(-1) != 0
        val cmd = Cmd.silentWorker(apkPath, "start", userId, service, skipDirectAm, preferDm = preferDm)
        val out = run(cmd, timeoutMs = WORKER_TIMEOUT_MS).trim()
        for (line in out.lineSequence().take(30)) {
            log.log("worker: $line")
        }
        if (out.contains("META:AM_NOT_EXPORTED")) {
            amStartBlockedForUid = true
        }
        val up = AndroidAutoServer.isRunning() || waitForServer(1_200L)
        if (up) {
            lastMethod = when {
                out.contains("RESULT:OK:am-") -> "Direct am command"
                out.contains("RESULT:OK:vdm-offscreen") -> "Silent virtual display (VDM)"
                out.contains("RESULT:OK:dm-offscreen") -> "Silent virtual display"
                else -> "Silent background worker"
            }
            log.log("silent worker succeeded ($lastMethod)")
        } else {
            log.log("silent worker did not bring up port 5277")
        }
        up
    }

    /**
     * Stops Android Auto's head unit server cleanly in the background as a single command:
     * - On root (`uid=0`) or first run: tries `am stop-service --user <u0> -n <component>`.
     * - When `stop-service` fails / isn't exported (standard `uid=2000`): executes
     *   `am force-stop --user <u0> com.google.android.projection.gearhead` directly in ~120 ms!
     */
    private fun stopServiceOrForceStop(context: Context, log: DiagnosticLogger): Boolean {
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val userId = currentUserId()
        if (uid == 0 || !amStopBlockedForUid) {
            val service = component(context) ?: ComponentName(AA_PACKAGE, DEFAULT_SERVICE_CLASS)
            val stopOut = run(Cmd.stopService(userId, service)).trim()
            log.log("am stop-service -> $stopOut")
            val stopFailed = stopOut.contains("Error stopping service", ignoreCase = true) ||
                stopOut.contains("not exported", ignoreCase = true) ||
                stopOut.contains("Permission Denial", ignoreCase = true)
            if (stopFailed && uid != 0) {
                amStopBlockedForUid = true
            }
            if (!stopFailed) {
                val waitUntil = System.currentTimeMillis() + 900L
                while (System.currentTimeMillis() < waitUntil) {
                    if (!AndroidAutoServer.isRunning()) {
                        lastMethod = "Direct am stop-service"
                        log.log("head unit server stopped cleanly via stop-service")
                        return true
                    }
                    Thread.sleep(150)
                }
            }
        }
        val forceOut = run(Cmd.forceStopPackage(userId, AA_PACKAGE)).trim()
        log.log("am force-stop --user $userId $AA_PACKAGE -> $forceOut")
        val forceUntil = System.currentTimeMillis() + 1_500L
        while (System.currentTimeMillis() < forceUntil) {
            if (!AndroidAutoServer.isRunning()) break
            Thread.sleep(120)
        }
        val stopped = !AndroidAutoServer.isRunning()
        if (stopped) lastMethod = "Direct am force-stop"
        log.log("head unit server stopped after force-stop: $stopped")
        return stopped
    }

    private fun startByTapping(context: Context, log: DiagnosticLogger): Boolean = synchronized(running) {
        if (AndroidAutoServer.isRunning()) true else tapStart(context, log)
    }

    private fun tapStart(context: Context, log: DiagnosticLogger): Boolean {
        if (!waitForShizuku()) {
            log.log("tapStart aborted: Shizuku binder not ready")
            return false
        }
        val power = context.getSystemService(PowerManager::class.java)
        if (power?.isInteractive == false) log.log("wake -> ${run(Cmd.key(Cmd.Key.WAKEUP))}")
        log.log("dismiss keyguard -> ${run(Cmd.dismissKeyguard())}")
        log.log("open AA settings -> ${run(Cmd.openAaSettings(currentUserId())).take(200)}")
        var tapped = false
        var menuOpened = false
        var reopens = 0
        var aaShowing = false
        try {
            for (attempt in 1..10) {
                if (AndroidAutoServer.isRunning()) {
                    log.log("server became active during tap-start attempt $attempt")
                    lastMethod = "Screen tap fallback"
                    return true
                }
                Thread.sleep(if (attempt == 1) 350 else 250)
                if (AndroidAutoServer.isRunning()) return true
                val dump = dumpScreen()
                if (dump.contains("binder haven't been received", ignoreCase = true)) {
                    log.log("attempt $attempt: Shizuku binder still settling -- waiting 500ms")
                    Thread.sleep(500)
                    waitForShizuku()
                    continue
                }
                val decisionJson = NativeBridge.inspectHeadUnitUiJson(dump, !menuOpened)
                val dec = JSONObject(decisionJson)
                aaShowing = dec.optBoolean("aaInFront", false)
                val nodeCount = dec.optInt("nodeCount", 0)
                if (!aaShowing) {
                    val pkgs = dec.optJSONArray("seenPackages")?.let { arr ->
                        (0 until arr.length()).map { arr.optString(it) }
                    }.orEmpty()
                    val why = if (nodeCount == 0) dump.take(300) else pkgs.toString()
                    log.log("attempt $attempt: Android Auto not in front ($nodeCount nodes): $why")
                    if (nodeCount > 0 && reopens < MAX_REOPENS) {
                        reopens++
                        menuOpened = false
                        log.log("reopen AA settings ($reopens/$MAX_REOPENS) -> ${run(Cmd.openAaSettings(currentUserId())).take(200)}")
                        Thread.sleep(900)
                    }
                    continue
                }
                when (dec.optString("action")) {
                    "already_running" -> {
                        log.log("menu says Stop head unit server -- already running")
                        break
                    }
                    "tap_start" -> {
                        val x = dec.optInt("tapX")
                        val y = dec.optInt("tapY")
                        val where = dec.optString("tapWhere")
                        log.log("tap Start head unit server at $where -> ${run(Cmd.tap(x, y))}")
                        tapped = true
                        break
                    }
                    "tap_overflow" -> {
                        val x = dec.optInt("tapX")
                        val y = dec.optInt("tapY")
                        val where = dec.optString("tapWhere")
                        log.log("attempt $attempt: open menu at $where -> ${run(Cmd.tap(x, y))}")
                        menuOpened = true
                    }
                    "press_back" -> {
                        log.log("attempt $attempt: AA is on a sub-screen/dialog -- pressing BACK to reach root menu")
                        run(Cmd.key(Cmd.Key.BACK))
                        menuOpened = false
                    }
                    else -> if (!menuOpened) {
                        log.log("attempt $attempt: no menu button found -- trying menu key -> ${run(Cmd.key(Cmd.Key.MENU))}")
                        menuOpened = true
                    } else {
                        val labels = dec.optJSONArray("aaLabels")?.let { arr ->
                            (0 until arr.length()).map { arr.optString(it) }
                        }.orEmpty()
                        log.log("attempt $attempt: no Start head unit server on screen: $labels")
                    }
                }
            }
            val up = tapped && waitForServer(LISTEN_WAIT_MS)
            if (up) lastMethod = "Screen tap fallback"
            log.log("tap start ${if (up) "worked" else "did not start the server"} (tapped=$tapped)")
            return up || AndroidAutoServer.isRunning()
        } finally {
            if (aaShowing) {
                Thread({
                    Thread.sleep(250)
                    log.log("back -> ${run(Cmd.key(Cmd.Key.BACK))}")
                }, "hu-autostart-back").start()
            }
        }
    }

    private fun startAfterUnlock(app: Context) {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                clearUnlockWait(app)
                Thread({
                    if (enabled(app) && !AndroidAutoServer.isRunning() && shizukuReady()) {
                        val log = DiagnosticLogger(app, "hu-autostart")
                        if (!startServiceDirect(app, log) && !startViaSilentWorker(app, log)) {
                            if (!AppSettings.shizukuSilentOnly(app)) startByTapping(app, log)
                        }
                    }
                }, "hu-autostart-unlock").start()
            }
        }
        unlockReceiver = receiver
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun clearUnlockWait(app: Context) {
        val r = unlockReceiver ?: return
        unlockReceiver = null
        runCatching { app.unregisterReceiver(r) }
    }

    fun carConnected(session: Any) {
        sessions += session
        cancelStop()
    }

    fun carGone(context: Context, session: Any, stopServer: Boolean) {
        val wasOpen = sessions.remove(session)
        val app = context.applicationContext
        if (sessions.isEmpty()) main.post { clearUnlockWait(app) }
        if (!wasOpen || !stopServer || !enabled(app) || sessions.isNotEmpty()) return
        val delaySec = AppSettings.shizukuStopDelaySec(app)
        if (delaySec < 0) {
            DiagnosticLogger(app, "hu-autostart").log("carGone: keeping AA server running (delay=never)")
            return
        }
        val delayMs = delaySec * 1_000L
        runCatching {
            app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoforge:hu-autostop")
                .acquire(minOf(delayMs + 10_000L, 70_000L))
        }
        val stop = Runnable {
            pendingStop = null
            Thread({ stopNow(app) }, "hu-autostop").start()
        }
        cancelStop()
        pendingStop = stop
        main.postDelayed(stop, delayMs)
    }

    private fun cancelStop() {
        pendingStop?.let(main::removeCallbacks)
        pendingStop = null
    }

    private fun stopNow(context: Context) = synchronized(running) {
        val log = DiagnosticLogger(context, "hu-autostart")
        when {
            sessions.isNotEmpty() -> log.log("car is back -- leaving head unit server on")
            !AndroidAutoServer.isRunning() -> log.log("head unit server already off")
            !shizukuReady() -> log.log("Shizuku gone -- can't stop head unit server")
            else -> stopServiceOrForceStop(context, log)
        }
    }

    private fun waitForServer(timeoutMs: Long = LISTEN_WAIT_MS): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (AndroidAutoServer.isRunning()) return true
            Thread.sleep(200)
        }
        return AndroidAutoServer.isRunning()
    }

    private fun locked(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true

    private fun component(context: Context): ComponentName? {
        if (!aaInstalled(context)) return null
        val services = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(AA_PACKAGE, PackageManager.GET_SERVICES).services
        }.getOrNull().orEmpty()
        val match = services.firstOrNull { it.name.substringAfterLast('.') == SERVICE_SIMPLE_NAME }
        val className = match?.name?.takeIf { isSafeServiceName(it) } ?: DEFAULT_SERVICE_CLASS
        return ComponentName(AA_PACKAGE, className)
    }

    fun isSafeServiceName(name: String): Boolean = CLASS_NAME.matches(name)

    private fun aaInstalled(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(AA_PACKAGE, 0) }.isSuccess

    private fun shizukuAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun shizukuGranted(): Boolean =
        runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    private fun shizukuReady(): Boolean = shizukuAlive() && !Shizuku.isPreV11() && shizukuGranted()

    fun shizukuInstallReady(context: Context): Boolean = enabled(context) && shizukuReady()

    /** Streams a verified GitHub APK into `pm install -r -S <size>` (never via shell). */
    fun installApk(context: Context, apk: File): String {
        if (!shizukuInstallReady(context)) return "Shizuku install not enabled or not ready"
        if (!apk.exists() || apk.length() <= 0) return "APK missing"
        return run(Cmd.installFromStdin(apk.length()), stdin = apk)
    }

    /** Optional helper for Spare Phone Kiosk mode: dims or restores screen brightness via Shizuku. */
    fun setSpareBrightness(@Suppress("UNUSED_PARAMETER") context: Context, level: Int): Boolean {
        if (!shizukuReady()) return false
        val clamped = level.coerceIn(1, 255)
        val out = run(Cmd.setScreenBrightness(clamped))
        return !out.startsWith("failed") && !out.startsWith("timed out")
    }

    /**
     * Pauses or restores Android's Power Saving Mode (`low_power = 0|1`) via allowlisted
     * Shizuku shell commands (`settings put global low_power` + `cmd power set-mode` fallback).
     * Prevents Samsung One UI Power Saving from dropping USB AOA after ~1 second.
     */
    fun setPowerSaveModeViaShizuku(context: Context, enable: Boolean): Boolean {
        if (!shizukuReady()) return false
        val log = DiagnosticLogger(context.applicationContext, "hu-autostart")
        val out1 = run(Cmd.setLowPowerMode(enable), timeoutMs = 4_000L).trim()
        log.log("settings put global low_power ${if (enable) 1 else 0} -> ${out1.take(160)}")
        val failed1 = out1.contains("Exception", ignoreCase = true) ||
            out1.contains("denied", ignoreCase = true) ||
            out1.startsWith("failed") ||
            out1.startsWith("timed out")
        val pmNow = runCatching {
            context.applicationContext.getSystemService(PowerManager::class.java)?.isPowerSaveMode == enable
        }.getOrDefault(false)
        if (!failed1 && pmNow) return true
        val out2 = run(Cmd.cmdPowerSetMode(enable), timeoutMs = 4_000L).trim()
        log.log("cmd power set-mode ${if (enable) 1 else 0} -> ${out2.take(160)}")
        val failed2 = out2.contains("Exception", ignoreCase = true) ||
            out2.contains("denied", ignoreCase = true) ||
            out2.startsWith("failed") ||
            out2.startsWith("timed out")
        return !failed1 || !failed2
    }

    /**
     * Resets the USB-C gadget controller (`svc usb resetUsbGadget`) via Shizuku so a car head
     * unit stuck in charging-only mode immediately re-runs its AOA handshake without unplugging.
     */
    fun resetUsbGadgetViaShizuku(context: Context): Boolean {
        if (!shizukuReady()) return false
        val log = DiagnosticLogger(context.applicationContext, "hu-autostart")
        val out = run(Cmd.svcUsbResetGadget(), timeoutMs = 5_000L).trim()
        log.log("svc usb resetUsbGadget -> ${out.take(160)}")
        return !out.contains("Exception", ignoreCase = true) &&
            !out.contains("Unknown command", ignoreCase = true) &&
            !out.startsWith("failed") &&
            !out.startsWith("timed out")
    }

    /** Reads `sys.usb.state` via Shizuku for diagnostic logs when debugging charge-only USB ports. */
    fun readUsbStateViaShizuku(@Suppress("UNUSED_PARAMETER") context: Context): String {
        if (!shizukuReady()) return "shizuku-offline"
        return run(Cmd.getPropUsbState(), timeoutMs = 2_500L).trim().take(80).ifBlank { "unknown" }
    }

    /** Optional helper for Spare Phone Auto-Pilot: enables Wi-Fi/BT if turned off. */
    fun ensureRadiosViaShizuku(@Suppress("UNUSED_PARAMETER") context: Context) {
        if (!shizukuReady()) return
        run(Cmd.svcWifiEnable())
        run(Cmd.svcBluetoothEnable())
    }

    /** Optional helper for Main Phone Auto-Pilot fallback: tries `cmd wifi connect-network`. */
    fun tryShizukuWifiConnect(context: Context, ssid: String, pass: String): Boolean {
        if (!shizukuReady()) return false
        val cmd = Cmd.wifiConnectWpa2(ssid, pass) ?: return false
        val out = run(cmd)
        DiagnosticLogger(context, "hu-autostart").log("cmd wifi connect-network -> ${out.take(180)}")
        return !out.contains("error", ignoreCase = true) &&
            !out.contains("denied", ignoreCase = true) &&
            !out.contains("Exception", ignoreCase = true)
    }

    private fun dumpScreen(): String = try {
        run(Cmd.dumpUi())
        run(Cmd.readDump())
    } finally {
        run(Cmd.deleteDump())
    }

    class Cmd private constructor(val argv: List<String>) {
        enum class Key(val code: String) {
            BACK("4"),
            MENU("82"),
            WAKEUP("224"),
        }

        companion object {
            private const val AM = "/system/bin/am"
            private const val APP_PROCESS = "/system/bin/app_process"
            private const val CMD = "/system/bin/cmd"
            private const val DUMPSYS = "/system/bin/dumpsys"
            private const val GETPROP = "/system/bin/getprop"
            private const val SVC = "/system/bin/svc"
            private const val SETTINGS = "/system/bin/settings"
            private const val INPUT = "/system/bin/input"
            private const val UIAUTOMATOR = "/system/bin/uiautomator"
            private const val PHONE_DISPLAY = "0"
            private const val CAT = "/system/bin/cat"
            private const val PM = "/system/bin/pm"
            private const val WM = "/system/bin/wm"
            private const val RM = "/system/bin/rm"
            private const val DUMP_FILE = "/data/local/tmp/autoforge-ui.xml"
            private val SAFE_WIFI_TOKEN = Regex("^[\\x21-\\x7E]{1,64}$")
            private val SAFE_APK_PATH = Regex("^/[A-Za-z0-9_./+\\-=~@]+\\.apk$")

            fun startForegroundService(userId: Int, service: ComponentName): Cmd =
                startForegroundService(userId, service.packageName, service.className)

            fun startForegroundService(userId: Int, pkg: String, className: String): Cmd {
                require(pkg == AA_PACKAGE && isSafeServiceName(className))
                return Cmd(
                    listOf(AM, "start-foreground-service", "--user", userId.toString(), "-n", "$pkg/$className"),
                )
            }

            fun startService(userId: Int, service: ComponentName): Cmd =
                startService(userId, service.packageName, service.className)

            fun startService(userId: Int, pkg: String, className: String): Cmd {
                require(pkg == AA_PACKAGE && isSafeServiceName(className))
                return Cmd(
                    listOf(AM, "startservice", "--user", userId.toString(), "-n", "$pkg/$className"),
                )
            }

            fun stopService(userId: Int, service: ComponentName): Cmd =
                stopService(userId, service.packageName, service.className)

            fun stopService(userId: Int, pkg: String, className: String): Cmd {
                require(pkg == AA_PACKAGE && isSafeServiceName(className))
                return Cmd(
                    listOf(AM, "stop-service", "--user", userId.toString(), "-n", "$pkg/$className"),
                )
            }

            fun silentWorker(
                apkPath: String,
                action: String,
                userId: Int,
                service: ComponentName,
                skipDirectAm: Boolean,
                preferDm: Boolean = false,
            ): Cmd = silentWorker(apkPath, action, userId, service.packageName, service.className, skipDirectAm, preferDm)

            fun silentWorker(
                apkPath: String,
                action: String,
                userId: Int,
                pkg: String,
                className: String,
                skipDirectAm: Boolean,
                preferDm: Boolean = false,
            ): Cmd {
                require(SAFE_APK_PATH.matches(apkPath)) { "unsafe apk path" }
                require(action == "start" || action == "stop")
                require(pkg == AA_PACKAGE && isSafeServiceName(className))
                val args = mutableListOf(
                    APP_PROCESS,
                    "-Djava.class.path=$apkPath",
                    "/system/bin",
                    "--nice-name=autoforge:hu",
                    HeadUnitShellWorker::class.java.name,
                    action,
                    userId.toString(),
                    "$pkg/$className",
                    if (skipDirectAm) "skip_am" else "try_am",
                )
                if (preferDm) args.add("prefer_dm")
                return Cmd(args)
            }

            fun startBetterAutoListenTcp(userId: Int): Cmd = Cmd(
                listOf(
                    AM,
                    "start-foreground-service",
                    "--user",
                    userId.toString(),
                    "-a",
                    BETTERAUTO_ACTION_LISTEN_TCP,
                    "--ei",
                    "port",
                    AndroidAutoServer.PORT.toString(),
                    "-n",
                    "$BETTERAUTO_PACKAGE/$BETTERAUTO_SERVICE_CLASS",
                ),
            )

            fun forceStopPackage(userId: Int, pkg: String): Cmd {
                require(pkg == AA_PACKAGE || pkg == BETTERAUTO_PACKAGE)
                return Cmd(listOf(AM, "force-stop", "--user", userId.toString(), pkg))
            }

            fun pmEnable(userId: Int, pkg: String): Cmd {
                require(pkg == AA_PACKAGE || pkg == BETTERAUTO_PACKAGE)
                return Cmd(listOf(PM, "enable", "--user", userId.toString(), pkg))
            }

            fun pmDisableUser(userId: Int, pkg: String): Cmd {
                require(pkg == AA_PACKAGE || pkg == BETTERAUTO_PACKAGE)
                return Cmd(listOf(PM, "disable-user", "--user", userId.toString(), pkg))
            }

            fun openAaSettings(userId: Int) = Cmd(
                listOf(
                    AM,
                    "start",
                    "--user",
                    userId.toString(),
                    "-f",
                    "0x10008000",
                    "-a",
                    "$AA_PACKAGE.SETTINGS",
                    "-p",
                    AA_PACKAGE,
                ),
            )

            fun dismissKeyguard() = Cmd(listOf(WM, "dismiss-keyguard"))
            fun key(key: Key) = Cmd(listOf(INPUT, "-d", PHONE_DISPLAY, "keyevent", key.code))
            fun tap(x: Int, y: Int): Cmd {
                require(x in 0..20_000 && y in 0..20_000)
                return Cmd(listOf(INPUT, "-d", PHONE_DISPLAY, "tap", x.toString(), y.toString()))
            }

            fun installFromStdin(size: Long): Cmd {
                require(size in 1..(200L * 1024 * 1024))
                return Cmd(listOf(PM, "install", "-r", "-S", size.toString()))
            }

            fun svcWifiEnable() = Cmd(listOf(SVC, "wifi", "enable"))
            fun svcBluetoothEnable() = Cmd(listOf(SVC, "bluetooth", "enable"))
            fun svcUsbResetGadget() = Cmd(listOf(SVC, "usb", "resetUsbGadget"))
            fun getPropUsbState() = Cmd(listOf(GETPROP, "sys.usb.state"))

            fun setLowPowerMode(enable: Boolean) =
                Cmd(listOf(SETTINGS, "put", "global", "low_power", if (enable) "1" else "0"))

            fun cmdPowerSetMode(enable: Boolean) =
                Cmd(listOf(CMD, "power", "set-mode", if (enable) "1" else "0"))

            fun setScreenBrightness(level: Int): Cmd {
                val clamped = level.coerceIn(1, 255)
                return Cmd(listOf(SETTINGS, "put", "system", "screen_brightness", clamped.toString()))
            }

            fun wifiConnectWpa2(ssid: String, password: String): Cmd? {
                if (!SAFE_WIFI_TOKEN.matches(ssid) || !SAFE_WIFI_TOKEN.matches(password)) return null
                return Cmd(listOf(CMD, "wifi", "connect-network", ssid, "wpa2", password))
            }

            fun focusedWindow() = Cmd(listOf(DUMPSYS, "window", "displays"))
            fun dumpUi() = Cmd(listOf(UIAUTOMATOR, "dump", "--compressed", DUMP_FILE))
            fun readDump() = Cmd(listOf(CAT, DUMP_FILE))
            fun deleteDump() = Cmd(listOf(RM, "-f", DUMP_FILE))
        }
    }

    private fun run(cmd: Cmd, stdin: File? = null, timeoutMs: Long = COMMAND_TIMEOUT_MS): String = runCatching {
        val newProcess = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
        ).apply { isAccessible = true }
        val process = newProcess.invoke(null, cmd.argv.toTypedArray(), null, null) as ShizukuRemoteProcess
        try {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val readers = listOf(drain(process.inputStream, out), drain(process.errorStream, err))
            process.outputStream.use { sink -> stdin?.inputStream()?.use { it.copyTo(sink) } }
            val wait = if (stdin != null) INSTALL_TIMEOUT_MS else timeoutMs
            val done = process.waitForTimeout(wait, TimeUnit.MILLISECONDS)
            readers.forEach { it.join(1_000) }
            val text = synchronized(out) { out.toString(Charsets.UTF_8.name()) } + synchronized(err) { err.toString(Charsets.UTF_8.name()) }
            if (done) text else "timed out $text"
        } finally {
            runCatching { process.destroy() }
        }
    }.getOrElse { e -> "failed: ${e.cause ?: e}" }

    private fun drain(input: InputStream, into: ByteArrayOutputStream) = Thread {
        runCatching {
            val buf = ByteArray(8_192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                synchronized(into) { if (into.size() < MAX_OUTPUT) into.write(buf, 0, minOf(n, MAX_OUTPUT - into.size())) }
            }
        }
    }.also { it.isDaemon = true; it.start() }
}
