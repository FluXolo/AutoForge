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
 * Starts Android Auto's developer head unit server when a car connects and stops
 * it after the phone disconnects, provides one-tap manual Start/Stop for Home &
 * Quick Settings Tile, and installs verified GitHub updates via Shizuku.
 *
 * Every command uses fixed allowlisted system binaries executed directly via
 * Shizuku without a shell. UI dumps (used only as a fallback when `am` is
 * refused) are parsed and validated in Rust (`bridge_core::head_unit_ui`).
 */
object HeadUnitAutoStart {
    private const val AA_PACKAGE = "com.google.android.projection.gearhead"
    private const val SERVICE_SIMPLE_NAME = "DeveloperHeadUnitNetworkService"
    const val DEFAULT_SERVICE_CLASS =
        "com.google.android.projection.gearhead.companion.DeveloperHeadUnitNetworkService"
    private val CLASS_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_$]*)+$")
    const val PERMISSION_REQUEST_CODE = 6767
    private const val COMMAND_TIMEOUT_MS = 10_000L
    private const val LISTEN_WAIT_MS = 6_000L
    private const val MAX_OUTPUT = 1_000_000
    private const val SHIZUKU_WAIT_MS = 8_000L
    private const val INSTALL_TIMEOUT_MS = 180_000L
    private const val MAX_REOPENS = 2

    enum class Status { OFF, NO_ANDROID_AUTO, SHIZUKU_NOT_RUNNING, SHIZUKU_TOO_OLD, NEEDS_PERMISSION, READY }

    data class ToggleResult(val running: Boolean, val ok: Boolean, val detail: String)

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val sessions = Collections.synchronizedSet(HashSet<Any>())
    @Volatile private var pendingStop: Runnable? = null
    @Volatile private var unlockReceiver: BroadcastReceiver? = null
    @Volatile private var amStartBlockedForUid: Boolean = false
    private val running = Any()

    fun enabled(context: Context): Boolean = AppSettings.shizukuAutoStart(context)

    fun isShizukuReady(): Boolean = shizukuReady()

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

    fun start(context: Context, fromPrewarm: Boolean = false): Boolean {
        cancelStop()
        if (!enabled(context)) return false
        if (AndroidAutoServer.isRunning()) return true
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "hu-autostart")
        if (!waitForShizuku()) {
            log.log("Shizuku not ready (${status(app)}) -- leaving server to driver")
            return false
        }
        val uid = runCatching { Shizuku.getUid() }.getOrNull()
        log.log("Shizuku uid=$uid fromPrewarm=$fromPrewarm")
        if (startService(app, log)) return true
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
        log.log("manual start requested (uid=${runCatching { Shizuku.getUid() }.getOrNull()})")
        val ok = startService(app, log) || (!locked(app) && startByTapping(app, log))
        val up = AndroidAutoServer.isRunning()
        return ToggleResult(
            running = up,
            ok = ok || up,
            detail = if (up) "Head unit server started" else "Could not start server automatically",
        )
    }

    /** One-tap manual stop from Home or Quick Settings Tile (works even if auto-start is off). */
    fun stopManual(context: Context): ToggleResult {
        cancelStop()
        val app = context.applicationContext
        if (!AndroidAutoServer.isRunning()) {
            return ToggleResult(running = false, ok = true, detail = "Already stopped")
        }
        if (!shizukuReady()) {
            return ToggleResult(running = true, ok = false, detail = "Shizuku not ready")
        }
        val log = DiagnosticLogger(app, "hu-autostart")
        val stopped = stopServiceOrForceStop(app, log)
        return ToggleResult(
            running = !stopped,
            ok = stopped,
            detail = if (stopped) "Head unit server stopped" else "Server still listening",
        )
    }

    private fun waitForShizuku(): Boolean {
        if (shizukuReady()) return true
        val until = System.currentTimeMillis() + SHIZUKU_WAIT_MS
        while (!shizukuAlive() && System.currentTimeMillis() < until) Thread.sleep(200)
        return shizukuReady()
    }

    /**
     * Attempts to start `DeveloperHeadUnitNetworkService` directly via Shizuku
     * on BOTH non-rooted shell (`uid=2000`) and root (`uid=0`), trying
     * `am start-foreground-service -W` first, then without `-W`, then `am startservice`.
     */
    private fun startService(context: Context, log: DiagnosticLogger): Boolean {
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        if (amStartBlockedForUid && uid != 0) {
            log.log("skipping am start-foreground-service (non-exported for uid=$uid) -> using direct UI tap")
            return false
        }
        val service = component(context) ?: return false
        val attempts = listOf(
            "start-foreground-service -W" to Cmd.startForegroundServiceWait(service),
            "start-foreground-service" to Cmd.startForegroundService(service),
            "startservice" to Cmd.startService(service),
        )
        for ((label, cmd) in attempts) {
            val out = run(cmd).trim()
            log.log("am $label -> $out")
            val hardRejected = out.contains("Permission Denial", ignoreCase = true) ||
                out.contains("not exported", ignoreCase = true) ||
                out.contains("does not exist", ignoreCase = true)
            if (hardRejected) {
                // Fail fast (0ms wasted!) when Android rejects unexported service start from uid=2000.
                if (uid != 0 && out.contains("not exported", ignoreCase = true)) {
                    amStartBlockedForUid = true
                }
                break
            }
            val waitMs = if (label.endsWith("-W")) 2_000L else 1_500L
            if (waitForServer(waitMs)) {
                log.log("server listening ($label)")
                return true
            }
        }
        return false
    }

    private fun stopServiceOrForceStop(context: Context, log: DiagnosticLogger): Boolean {
        val service = component(context) ?: ComponentName(AA_PACKAGE, DEFAULT_SERVICE_CLASS)
        val stopOut = run(Cmd.stopService(service)).trim()
        log.log("am stop-service -> $stopOut")
        val stopFailed = stopOut.contains("Error stopping service", ignoreCase = true) ||
            stopOut.contains("not exported", ignoreCase = true) ||
            stopOut.contains("Permission Denial", ignoreCase = true)
        if (!stopFailed) {
            val waitUntil = System.currentTimeMillis() + 1_200L
            while (System.currentTimeMillis() < waitUntil) {
                if (!AndroidAutoServer.isRunning()) {
                    log.log("head unit server stopped cleanly via stop-service")
                    return true
                }
                Thread.sleep(200)
            }
        }
        log.log("fallback am force-stop $AA_PACKAGE -> ${run(Cmd.forceStopAa()).trim()}")
        val forceUntil = System.currentTimeMillis() + 1_500L
        while (System.currentTimeMillis() < forceUntil) {
            if (!AndroidAutoServer.isRunning()) break
            Thread.sleep(150)
        }
        val stopped = !AndroidAutoServer.isRunning()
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
        log.log("open AA settings -> ${run(Cmd.openAaSettings()).take(200)}")
        var tapped = false
        var menuOpened = false
        var reopens = 0
        var aaShowing = false
        try {
            for (attempt in 1..10) {
                if (AndroidAutoServer.isRunning()) {
                    log.log("server became active during tap-start attempt $attempt")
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
                        log.log("reopen AA settings ($reopens/$MAX_REOPENS) -> ${run(Cmd.openAaSettings()).take(200)}")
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
                        if (!startService(app, log)) startByTapping(app, log)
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
            else -> {
                stopServiceOrForceStop(context, log)
            }
        }
    }

    private fun waitForServer(timeoutMs: Long = LISTEN_WAIT_MS): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (AndroidAutoServer.isRunning()) return true
            Thread.sleep(250)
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
        return run(Cmd.installFromStdin(apk.length()), apk)
    }

    /** Optional helper for Spare Phone Kiosk mode: dims or restores screen brightness via Shizuku. */
    fun setSpareBrightness(context: Context, level: Int): Boolean {
        if (!shizukuReady()) return false
        val clamped = level.coerceIn(1, 255)
        val out = run(Cmd.setScreenBrightness(clamped))
        return !out.startsWith("failed") && !out.startsWith("timed out")
    }

    /** Optional helper for Spare Phone Auto-Pilot: enables Wi-Fi/BT if turned off. */
    fun ensureRadiosViaShizuku(context: Context) {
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
            private const val CMD = "/system/bin/cmd"
            private const val DUMPSYS = "/system/bin/dumpsys"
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

            fun startForegroundServiceWait(service: ComponentName): Cmd {
                require(service.packageName == AA_PACKAGE && isSafeServiceName(service.className))
                return Cmd(listOf(AM, "start-foreground-service", "-W", "-n", service.flattenToString()))
            }

            fun startForegroundService(service: ComponentName): Cmd {
                require(service.packageName == AA_PACKAGE && isSafeServiceName(service.className))
                return Cmd(listOf(AM, "start-foreground-service", "-n", service.flattenToString()))
            }

            fun startService(service: ComponentName): Cmd {
                require(service.packageName == AA_PACKAGE && isSafeServiceName(service.className))
                return Cmd(listOf(AM, "startservice", "-n", service.flattenToString()))
            }

            fun stopService(service: ComponentName): Cmd {
                require(service.packageName == AA_PACKAGE && isSafeServiceName(service.className))
                return Cmd(listOf(AM, "stop-service", "-n", service.flattenToString()))
            }

            fun openAaSettings() = Cmd(listOf(AM, "start", "-a", "$AA_PACKAGE.SETTINGS", "-p", AA_PACKAGE))
            fun dismissKeyguard() = Cmd(listOf(WM, "dismiss-keyguard"))
            fun forceStopAa() = Cmd(listOf(AM, "force-stop", AA_PACKAGE))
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

    private fun run(cmd: Cmd, stdin: File? = null): String = runCatching {
        val newProcess = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
        ).apply { isAccessible = true }
        val process = newProcess.invoke(null, cmd.argv.toTypedArray(), null, null) as ShizukuRemoteProcess
        try {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val readers = listOf(drain(process.inputStream, out), drain(process.errorStream, err))
            process.outputStream.use { sink -> stdin?.inputStream()?.use { it.copyTo(sink) } }
            val done = process.waitForTimeout(if (stdin != null) INSTALL_TIMEOUT_MS else COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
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
