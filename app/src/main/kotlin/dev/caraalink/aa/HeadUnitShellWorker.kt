package dev.caraalink.aa

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.companion.CompanionDeviceManager
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.os.Build
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import java.io.File
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.system.exitProcess

/**
 * Standalone Shizuku shell worker (`app_process`) that starts or stops Android Auto's
 * Developer Head Unit Server **100% silently in the background** without ever waking,
 * unlocking, or flashing anything on the phone's physical screen (`display 0`).
 *
 * Execution flow for `start`:
 * 1. Direct single-command `am start-foreground-service --user <u0> -n <component>`
 *    (succeeds instantly in ~150 ms when Shizuku runs as root `uid=0` or when exported).
 * 2. Invisible off-screen Virtual Display (`displayId = D != 0`) backed by a dummy
 *    `ImageReader` surface:
 *    - On Android 14+ (API 34+, including Samsung Android 17): creates a `VirtualDevice`
 *      with `LOCK_STATE_ALWAYS_UNLOCKED` (independent power/unlock state — works even
 *      while the phone is locked in your pocket!).
 *    - Fallback (Android 10–13 or if VDM accessibility isolation blocks introspection):
 *      creates a trusted off-screen `DisplayManager` virtual display (still never shown
 *      on display 0).
 *    - Launches `com.google.android.projection.gearhead.SETTINGS` strictly onto display `D`
 *      with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK`, inspects ONLY display `D`
 *      via in-process `UiAutomation`, clicks "More options" -> "Start head unit server"
 *      on display `D`, verifies `127.0.0.1:5277` is listening, and destroys display `D`.
 *
 * Security: invoked directly via allowlisted `/system/bin/app_process` (no `/system/bin/sh`),
 * validates component names strictly against `com.google.android.projection.gearhead`, and
 * interacts ONLY with nodes belonging to `com.google.android.projection.gearhead` on display `D`.
 */
object HeadUnitShellWorker {

    private const val AA_PACKAGE = "com.google.android.projection.gearhead"
    private const val DEFAULT_SERVICE =
        "com.google.android.projection.gearhead/com.google.android.projection.gearhead.companion.DeveloperHeadUnitNetworkService"
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val APP_STREAMING_ROLE = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
    private const val ASSOCIATION_ADDRESS = "02:41:46:48:55:01"
    private const val DISPLAY_W = 1080
    private const val DISPLAY_H = 1920
    private const val DISPLAY_DPI = 320
    private const val LOCK_STATE_ALWAYS_UNLOCKED = 1
    private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
    private const val INJECT_ASYNC = 0
    private const val FLAG_DONT_SUPPRESS_A11Y = 1
    private const val AA_PORT = 5277
    private const val HARD_WATCHDOG_MS = 15_000L

    private val SAFE_COMPONENT =
        Regex("^com\\.google\\.android\\.projection\\.gearhead/[A-Za-z0-9_.$]+$")

    private data class OffscreenDisplay(
        val displayId: Int,
        val label: String,
        val tap: (Int, Int) -> Unit,
        val sendKey: (Int) -> Unit,
        val close: () -> Unit,
    )

    @JvmStatic
    fun main(args: Array<String>) {
        // Hard kill-switch so a wedged binder call can never leak a virtual display.
        Thread({
            Thread.sleep(HARD_WATCHDOG_MS)
            log("watchdog expired after ${HARD_WATCHDOG_MS}ms -- exiting")
            System.out.flush()
            exitProcess(2)
        }, "hu-worker-watchdog").apply { isDaemon = true; start() }

        val action = args.getOrNull(0)?.lowercase() ?: "start"
        val userId = args.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 999) ?: 0
        val component = args.getOrNull(2)?.takeIf { SAFE_COMPONENT.matches(it) } ?: DEFAULT_SERVICE
        val skipDirectAm = args.getOrNull(3) == "skip_am"
        val preferDm = args.getOrNull(4) == "prefer_dm"

        val code = try {
            when (action) {
                "stop" -> runStop(userId, component)
                else -> runStart(userId, component, skipDirectAm, preferDm)
            }
        } catch (t: Throwable) {
            log("fatal: ${t.cause ?: t}")
            1
        }
        System.out.flush()
        exitProcess(code)
    }

    private fun runStop(userId: Int, component: String): Int {
        if (!isPortListening(AA_PORT)) {
            println("RESULT:OK:already-stopped")
            return 0
        }
        val uid = Process.myUid()
        if (uid == 0) {
            val out = exec("/system/bin/am", "stop-service", "--user", userId.toString(), "-n", component)
            log("am stop-service -> ${out.take(180)}")
            if (waitPortClosed(700L)) {
                println("RESULT:OK:am-stop-service")
                return 0
            }
        }
        val forceOut = exec("/system/bin/am", "force-stop", "--user", userId.toString(), AA_PACKAGE)
        log("am force-stop -> ${forceOut.take(180)}")
        return if (waitPortClosed(1_500L)) {
            println("RESULT:OK:force-stop")
            0
        } else {
            println("RESULT:FAIL:still-listening")
            1
        }
    }

    private fun runStart(
        userId: Int,
        component: String,
        skipDirectAm: Boolean,
        preferDm: Boolean = false,
    ): Int {
        if (isPortListening(AA_PORT)) {
            println("RESULT:OK:already-running")
            return 0
        }
        val uid = Process.myUid()
        log("worker uid=$uid user=$userId sdk=${Build.VERSION.SDK_INT} skipDirectAm=$skipDirectAm preferDm=$preferDm")

        // Tier 1: Single-command direct service start (instant ~150 ms when root or exported).
        if (uid == 0 || !skipDirectAm) {
            val fgsOut = exec(
                "/system/bin/am",
                "start-foreground-service",
                "--user",
                userId.toString(),
                "-n",
                component,
            )
            log("am start-foreground-service -> ${fgsOut.take(220)}")
            val rejected = fgsOut.contains("not exported", ignoreCase = true) ||
                fgsOut.contains("Permission Denial", ignoreCase = true) ||
                fgsOut.contains("does not exist", ignoreCase = true)
            if (!rejected) {
                if (waitPortOpen(1_400L, initialDelayMs = 250L)) {
                    println("RESULT:OK:am-fgs")
                    return 0
                }
                val svcOut = exec(
                    "/system/bin/am",
                    "startservice",
                    "--user",
                    userId.toString(),
                    "-n",
                    component,
                )
                log("am startservice -> ${svcOut.take(220)}")
                if (waitPortOpen(1_200L, initialDelayMs = 250L)) {
                    println("RESULT:OK:am-startservice")
                    return 0
                }
            } else if (uid != 0) {
                println("META:AM_NOT_EXPORTED")
            }
        }

        // Tier 2: 100% invisible off-screen Virtual Display (NEVER touches physical display 0).
        @Suppress("DEPRECATION")
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
        val shellCtx = createShellContext() ?: run {
            println("RESULT:FAIL:no-shell-context")
            return 1
        }

        fun tryVdm(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
            val vdmDisplay = runCatching { createVdmOffscreenDisplay(shellCtx, userId) }
                .onFailure { log("VDM offscreen display unavailable: ${it.cause ?: it}") }
                .getOrNull() ?: return false
            val outcome = runOnOffscreenDisplay(vdmDisplay, userId)
            if (outcome == 0) {
                println("RESULT:OK:vdm-offscreen")
                return true
            }
            log("VDM offscreen attempt did not start server (code=$outcome)")
            return false
        }

        fun tryDm(): Boolean {
            val dmDisplay = runCatching { createDmOffscreenDisplay(shellCtx) }
                .onFailure { log("DM offscreen display unavailable: ${it.cause ?: it}") }
                .getOrNull() ?: return false
            val outcome = runOnOffscreenDisplay(dmDisplay, userId)
            if (outcome == 0) {
                println("RESULT:OK:dm-offscreen")
                return true
            }
            log("DM offscreen attempt did not start server (code=$outcome)")
            return false
        }

        if (preferDm) {
            if (tryDm() || tryVdm()) return 0
        } else {
            if (tryVdm() || tryDm()) return 0
        }

        println("RESULT:FAIL:offscreen-failed")
        return 1
    }

    /**
     * Launches Android Auto Settings strictly onto [display], inspects ONLY [display]'s
     * accessibility windows via in-process `UiAutomation`, triggers Start head unit server,
     * waits for port 5277, and tears down [display] cleanly.
     */
    private fun runOnOffscreenDisplay(display: OffscreenDisplay, userId: Int): Int {
        val uiThread = HandlerThread("hu-uiautomation").apply { start() }
        var uiAutomation: UiAutomation? = null
        try {
            uiAutomation = connectUiAutomation(uiThread.looper)
            if (uiAutomation == null) {
                log("${display.label}: UiAutomation unavailable")
                return 1
            }

            // Launch AA Settings ONLY onto hidden display D (FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK).
            val launchOut = exec(
                "/system/bin/am",
                "start",
                "--display",
                display.displayId.toString(),
                "--user",
                userId.toString(),
                "-f",
                "0x10008000",
                "-a",
                "$AA_PACKAGE.SETTINGS",
                "-p",
                AA_PACKAGE,
            )
            log("${display.label}: launch AA on display ${display.displayId} -> ${launchOut.take(180)}")

            var menuOpened = false
            var zeroNodeStreak = 0
            var tappedStart = false

            for (attempt in 1..10) {
                if (isPortListening(AA_PORT)) return 0
                Thread.sleep(if (attempt == 1) 420L else 260L)
                if (isPortListening(AA_PORT)) return 0

                val roots = collectDisplayRoots(uiAutomation, display.displayId)
                val nodes = flattenAaNodes(roots)
                try {
                    if (nodes.isEmpty()) {
                        zeroNodeStreak++
                        log("${display.label}: attempt $attempt -> 0 AA nodes on display ${display.displayId}")
                        if (zeroNodeStreak == 2) {
                            // Try waking/nudging the menu directly via KEYCODE_MENU on display D only.
                            display.sendKey(KeyEvent.KEYCODE_MENU)
                            menuOpened = true
                        }
                        if (zeroNodeStreak >= 4) {
                            // Bail out early so DisplayManager fallback can run cleanly.
                            return 2
                        }
                        continue
                    }
                    zeroNodeStreak = 0

                    // 1. Already running?
                    if (nodes.any { isStopHeadUnitLabel(it.label) }) {
                        log("${display.label}: 'Stop head unit server' visible -> already running")
                        return if (waitPortOpen(1_500L)) 0 else 1
                    }

                    // 2. Start head unit server visible!
                    val startNode = nodes.firstOrNull { isStartHeadUnitLabel(it.label) }
                    if (startNode != null) {
                        log("${display.label}: clicking '${startNode.label}' at ${startNode.bounds}")
                        val clicked = clickNodeOrTap(startNode, display)
                        log("${display.label}: clickStart=$clicked")
                        tappedStart = true
                        // Give DeveloperHeadUnitNetworkService 350 ms to bind TCP 5277 cleanly
                        // before our passive listener check runs, then let it settle 250 ms
                        // before tearing down the off-screen display.
                        if (waitPortOpen(1_400L, initialDelayMs = 350L)) {
                            Thread.sleep(250L)
                            return 0
                        }
                        // If ACTION_CLICK didn't trigger menu dispatch on this ROM, tap the bounds on display D directly.
                        val cx = startNode.bounds.centerX().coerceIn(1, DISPLAY_W - 1)
                        val cy = startNode.bounds.centerY().coerceIn(1, DISPLAY_H - 1)
                        log("${display.label}: reinforcing with direct offscreen tap ($cx,$cy)")
                        display.tap(cx, cy)
                        if (waitPortOpen(2_200L, initialDelayMs = 350L)) {
                            Thread.sleep(250L)
                            return 0
                        }
                        continue
                    }

                    // 3. Overflow / More options button?
                    val overflow = findOverflowNode(nodes, allowPositionalGuess = !menuOpened)
                    if (overflow != null) {
                        log("${display.label}: attempt $attempt clicking overflow '${overflow.label}' at ${overflow.bounds}")
                        clickNodeOrTap(overflow, display)
                        menuOpened = true
                        continue
                    }

                    // 4. Stuck on Developer settings or dialog sub-screen?
                    if (isSubscreenOrDialog(nodes)) {
                        log("${display.label}: attempt $attempt sub-screen detected -- BACK on display ${display.displayId}")
                        display.sendKey(KeyEvent.KEYCODE_BACK)
                        menuOpened = false
                        continue
                    }

                    // 5. Fallback: press MENU key on display D.
                    if (!menuOpened) {
                        log("${display.label}: attempt $attempt sending MENU key to display ${display.displayId}")
                        display.sendKey(KeyEvent.KEYCODE_MENU)
                        menuOpened = true
                    } else {
                        val sample = nodes.mapNotNull { it.label.takeIf { s -> s.isNotBlank() } }.take(8)
                        log("${display.label}: attempt $attempt menu open but Start item not found: $sample")
                    }
                } finally {
                    for (r in roots) {
                        @Suppress("DEPRECATION")
                        runCatching { r.recycle() }
                    }
                }
            }

            return if (tappedStart && waitPortOpen(2_000L)) 0 else 1
        } finally {
            runCatching { display.sendKey(KeyEvent.KEYCODE_BACK) }
            runCatching { Thread.sleep(100L) }
            runCatching { uiAutomation?.let { disconnectUiAutomation(it) } }
            runCatching { uiThread.quitSafely() }
            runCatching { display.close() }
        }
    }

    private data class FlatNode(
        val node: AccessibilityNodeInfo,
        val label: String,
        val desc: String,
        val clickable: Boolean,
        val bounds: Rect,
    )

    private fun clickNodeOrTap(target: FlatNode, display: OffscreenDisplay): Boolean {
        // First try direct Accessibility ACTION_CLICK on node or its nearest clickable parent (works even during animation).
        var cur: AccessibilityNodeInfo? = target.node
        var depth = 0
        while (cur != null && depth < 5) {
            val candidate = cur
            if (candidate.isClickable) {
                val ok = runCatching { candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                if (ok) return true
            }
            cur = candidate.parent
            depth++
        }
        // Fallback: synthesize a direct touch tap at bounds center ONLY on display D!
        val cx = target.bounds.centerX().coerceIn(1, DISPLAY_W - 1)
        val cy = target.bounds.centerY().coerceIn(1, DISPLAY_H - 1)
        display.tap(cx, cy)
        return true
    }

    private fun collectDisplayRoots(ui: UiAutomation, displayId: Int): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()

        // Source 1: getWindowsOnAllDisplays() (API 30+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val byDisplay = ui.windowsOnAllDisplays
                val list = byDisplay.get(displayId)
                if (list != null) {
                    for (w in list) {
                        w.root?.let { roots.add(it) }
                    }
                }
            }
        }

        // Source 2: API 34+ display-scoped getRootInActiveWindow(int displayId)
        if (roots.isEmpty()) {
            runCatching {
                val m = UiAutomation::class.java.getMethod("getRootInActiveWindow", Int::class.javaPrimitiveType)
                val r = m.invoke(ui, displayId) as? AccessibilityNodeInfo
                if (r != null) roots.add(r)
            }
        }

        // Source 3: windows list filtered by displayId (API 30+)
        if (roots.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                for (w: AccessibilityWindowInfo in ui.windows) {
                    if (w.displayId == displayId) {
                        w.root?.let { roots.add(it) }
                    }
                }
            }
        }
        return roots
    }

    private fun flattenAaNodes(roots: List<AccessibilityNodeInfo>): List<FlatNode> {
        val out = ArrayList<FlatNode>(64)
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 40) return
            val pkg = node.packageName?.toString().orEmpty()
            if (pkg == AA_PACKAGE) {
                val text = node.text?.toString().orEmpty().trim()
                val desc = node.contentDescription?.toString().orEmpty().trim()
                val label = "$text $desc".trim()
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    out.add(FlatNode(node, label, desc, node.isClickable, rect))
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                walk(node.getChild(i), depth + 1)
            }
        }
        for (r in roots) walk(r, 0)
        return out
    }

    private fun isStartHeadUnitLabel(label: String): Boolean {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        val words = lower.split(Regex("\\s+"))
        for (i in words.indices) {
            if (words[i] != "start") continue
            val r1 = words.getOrNull(i + 1)
            val r2 = words.getOrNull(i + 2)
            val r3 = words.getOrNull(i + 3)
            if ((r1 == "head" && r2 == "unit" && r3 == "server") ||
                (r1 == "headunit" && r2 == "server")
            ) {
                return true
            }
        }
        return trimmed.contains("بدء خادم") ||
            trimmed.contains("تشغيل خادم") ||
            lower.contains("avvia server") ||
            lower.contains("iniciar servidor") ||
            lower.contains("démarrer le serveur") ||
            lower.contains("headunit-server starten") ||
            lower.contains("server der headunit starten")
    }

    private fun isStopHeadUnitLabel(label: String): Boolean {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        val words = lower.split(Regex("\\s+"))
        for (i in words.indices) {
            if (words[i] != "stop") continue
            val r1 = words.getOrNull(i + 1)
            val r2 = words.getOrNull(i + 2)
            val r3 = words.getOrNull(i + 3)
            if ((r1 == "head" && r2 == "unit" && r3 == "server") ||
                (r1 == "headunit" && r2 == "server")
            ) {
                return true
            }
        }
        return trimmed.contains("إيقاف خادم") ||
            trimmed.contains("ايقاف خادم") ||
            lower.contains("interrompi server") ||
            lower.contains("detener servidor") ||
            lower.contains("arrêter le serveur") ||
            lower.contains("headunit-server beenden") ||
            lower.contains("headunit-server stoppen")
    }

    private fun findOverflowNode(nodes: List<FlatNode>, allowPositionalGuess: Boolean): FlatNode? {
        nodes.firstOrNull { n ->
            val d = n.desc.trim()
            val l = d.lowercase()
            l.contains("more options") ||
                l == "options" ||
                l.contains("altre opzioni") ||
                l.contains("más opciones") ||
                l.contains("plus d'options") ||
                l.contains("weitere optionen") ||
                d.contains("خيارات") ||
                d.contains("المزيد")
        }?.let { return it }

        if (!allowPositionalGuess) return null
        val maxH = nodes.maxOfOrNull { it.bounds.bottom } ?: DISPLAY_H
        return nodes
            .filter { n ->
                n.clickable &&
                    n.bounds.bottom <= maxH / 5 &&
                    n.label.isEmpty() &&
                    n.bounds.width() * 2 <= n.bounds.height() * 3
            }
            .maxByOrNull { it.bounds.right }
    }

    private fun isSubscreenOrDialog(nodes: List<FlatNode>): Boolean = nodes.any { n ->
        val l = n.label.lowercase()
        l == "developer settings" ||
            l == "application mode" ||
            l == "audio codec" ||
            l == "video resolution" ||
            l == "cancel" ||
            l == "clear all data" ||
            l == "force debug logging"
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun connectUiAutomation(looper: Looper): UiAutomation? = runCatching {
        val connClass = Class.forName("android.app.UiAutomationConnection")
        val connIface = Class.forName("android.app.IUiAutomationConnection")
        val conn = connClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, connIface)
            .apply { isAccessible = true }
        val ui = ctor.newInstance(looper, conn)
        val connected = runCatching {
            val m = UiAutomation::class.java.getDeclaredMethod("connect", Int::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(ui, FLAG_DONT_SUPPRESS_A11Y)
            true
        }.getOrElse {
            val m = UiAutomation::class.java.getDeclaredMethod("connect")
            m.isAccessible = true
            m.invoke(ui)
            true
        }
        if (connected) {
            runCatching {
                val info = ui.serviceInfo
                if (info != null) {
                    info.flags = info.flags or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    ui.serviceInfo = info
                }
            }
        }
        ui
    }.onFailure { log("connectUiAutomation failed: ${it.cause ?: it}") }.getOrNull()

    private fun disconnectUiAutomation(ui: UiAutomation) {
        runCatching {
            UiAutomation::class.java.getDeclaredMethod("disconnect").apply { isAccessible = true }.invoke(ui)
        }
    }

    @SuppressLint("PrivateApi")
    private fun createShellContext(): Context? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        val thread = atClass.getMethod("systemMain").invoke(null)
        val system = atClass.getMethod("getSystemContext").invoke(thread) as Context
        val pkgCtx = runCatching { system.createPackageContext(SHELL_PACKAGE, 0) }.getOrDefault(system)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ShellIdentityContextApi31(pkgCtx)
        } else {
            ShellIdentityContextBase(pkgCtx)
        }
    }.onFailure { log("createShellContext failed: ${it.cause ?: it}") }.getOrNull()

    private open class ShellIdentityContextBase(base: Context) : ContextWrapper(base) {
        override fun getOpPackageName(): String = SHELL_PACKAGE
        override fun getPackageName(): String = SHELL_PACKAGE
        override fun getApplicationContext(): Context = this
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class ShellIdentityContextApi31(base: Context) : ShellIdentityContextBase(base) {
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .setPid(Process.myPid())
                .build()
    }

    /**
     * Android 14+ VirtualDeviceManager off-screen display with `LOCK_STATE_ALWAYS_UNLOCKED`.
     * Runs independently of display 0 and stays unlocked even while the phone is locked!
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("PrivateApi")
    private fun createVdmOffscreenDisplay(shellCtx: Context, userId: Int): OffscreenDisplay {
        val assocId = ensureCompanionAssociation(shellCtx, userId)
        val paramsBuilderClass = Class.forName("android.companion.virtual.VirtualDeviceParams\$Builder")
        val paramsBuilder = paramsBuilderClass.getConstructor().newInstance()
        paramsBuilderClass.getMethod("setName", String::class.java).invoke(paramsBuilder, "AutoForgeBG")
        paramsBuilderClass.getMethod("setLockState", Int::class.javaPrimitiveType)
            .invoke(paramsBuilder, LOCK_STATE_ALWAYS_UNLOCKED)
        val params = paramsBuilderClass.getMethod("build").invoke(paramsBuilder)!!

        val vdm = systemManager(
            shellCtx,
            "android.companion.virtual.VirtualDeviceManager",
            "virtualdevice",
            "android.companion.virtual.IVirtualDeviceManager",
        )
        val virtualDevice = vdm.javaClass.getMethod("createVirtualDevice", Int::class.javaPrimitiveType, params.javaClass)
            .invoke(vdm, assocId, params) ?: error("createVirtualDevice returned null")

        val reader = ImageReader.newInstance(DISPLAY_W, DISPLAY_H, PixelFormat.RGBA_8888, 2)
        val flags = VIRTUAL_DISPLAY_FLAG_TRUSTED or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        val cfg = VirtualDisplayConfig.Builder("autoforge-bg-hu", DISPLAY_W, DISPLAY_H, DISPLAY_DPI)
            .setSurface(reader.surface)
            .setFlags(flags)
            .build()
        val makeDisplay = virtualDevice.javaClass.getMethod(
            "createVirtualDisplay",
            VirtualDisplayConfig::class.java,
            Executor::class.java,
            VirtualDisplay.Callback::class.java,
        )
        val vDisplay = makeDisplay.invoke(virtualDevice, cfg, null, null) as VirtualDisplay?
            ?: run {
                runCatching { virtualDevice.javaClass.getMethod("close").invoke(virtualDevice) }
                runCatching { reader.close() }
                error("createVirtualDisplay returned null")
            }
        val displayId = vDisplay.display.displayId
        val touchscreen = runCatching {
            createVirtualInputDevice(virtualDevice, "VirtualTouchscreenConfig", "createVirtualTouchscreen", displayId, "AutoForge touch", DISPLAY_W, DISPLAY_H)
        }.getOrNull()
        val dpad = runCatching {
            createVirtualInputDevice(virtualDevice, "VirtualDpadConfig", "createVirtualDpad", displayId, "AutoForge dpad")
        }.getOrNull()
        log("VDM offscreen display created id=$displayId (touch=${touchscreen != null} dpad=${dpad != null})")

        return OffscreenDisplay(
            displayId = displayId,
            label = "vdm[$displayId]",
            tap = { x, y ->
                if (touchscreen != null) {
                    sendVirtualTouch(touchscreen, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat())
                    Thread.sleep(45L)
                    sendVirtualTouch(touchscreen, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat())
                } else {
                    injectTapOnDisplay(displayId, x, y)
                }
            },
            sendKey = { code ->
                if (dpad != null && code == KeyEvent.KEYCODE_BACK) {
                    sendVirtualKey(dpad, code, KeyEvent.ACTION_DOWN)
                    Thread.sleep(30L)
                    sendVirtualKey(dpad, code, KeyEvent.ACTION_UP)
                } else {
                    injectKeyOnDisplay(displayId, code)
                }
            },
            close = {
                touchscreen?.let { runCatching { it.javaClass.getMethod("close").invoke(it) } }
                dpad?.let { runCatching { it.javaClass.getMethod("close").invoke(it) } }
                runCatching { vDisplay.release() }
                runCatching { virtualDevice.javaClass.getMethod("close").invoke(virtualDevice) }
                runCatching { reader.close() }
            },
        )
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun ensureCompanionAssociation(shellCtx: Context, userId: Int): Int {
        findShellAssociation(shellCtx)?.let { return it }
        val out = exec(
            "/system/bin/cmd",
            "companiondevice",
            "associate",
            userId.toString(),
            SHELL_PACKAGE,
            ASSOCIATION_ADDRESS,
            APP_STREAMING_ROLE,
        )
        log("cmd companiondevice associate -> ${out.take(160)}")
        repeat(10) {
            findShellAssociation(shellCtx)?.let { return it }
            Thread.sleep(150L)
        }
        return findShellAssociation(shellCtx) ?: error("no companion association created")
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun findShellAssociation(shellCtx: Context): Int? {
        val cdm = systemManager(
            shellCtx,
            CompanionDeviceManager::class.java.name,
            "companiondevice",
            "android.companion.ICompanionDeviceManager",
        ) as CompanionDeviceManager
        val mine = cdm.myAssociations.filter { info ->
            val selfManaged = runCatching {
                info.javaClass.getMethod("isSelfManaged").invoke(info) as? Boolean ?: false
            }.getOrDefault(false)
            !selfManaged
        }
        return (
            mine.firstOrNull { it.deviceProfile == APP_STREAMING_ROLE }
                ?: mine.firstOrNull { it.deviceMacAddress?.toString().equals(ASSOCIATION_ADDRESS, ignoreCase = true) }
            )?.id
    }

    private fun createVirtualInputDevice(
        device: Any,
        configName: String,
        createMethod: String,
        displayId: Int,
        name: String,
        vararg size: Int,
    ): Any {
        val builderClass = Class.forName("android.hardware.input.$configName\$Builder")
        val builder = if (size.isEmpty()) {
            builderClass.getConstructor().newInstance()
        } else {
            builderClass.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance(size[0], size[1])
        }
        builderClass.getMethod("setAssociatedDisplayId", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(builder, displayId)
        builderClass.getMethod("setInputDeviceName", String::class.java)
            .apply { isAccessible = true }.invoke(builder, name)
        val cfg = builderClass.getMethod("build").invoke(builder)!!
        return device.javaClass.getMethod(createMethod, cfg.javaClass).invoke(device, cfg)!!
    }

    private fun sendVirtualTouch(touchscreen: Any, action: Int, x: Float, y: Float) {
        runCatching {
            val evClass = Class.forName("android.hardware.input.VirtualTouchEvent")
            val bClass = Class.forName("android.hardware.input.VirtualTouchEvent\$Builder")
            val b = bClass.getConstructor().newInstance()
            bClass.getMethod("setPointerId", Int::class.javaPrimitiveType).invoke(b, 0)
            bClass.getMethod("setToolType", Int::class.javaPrimitiveType).invoke(b, MotionEvent.TOOL_TYPE_FINGER)
            bClass.getMethod("setAction", Int::class.javaPrimitiveType).invoke(b, action)
            bClass.getMethod("setX", Float::class.javaPrimitiveType).invoke(b, x)
            bClass.getMethod("setY", Float::class.javaPrimitiveType).invoke(b, y)
            bClass.getMethod("setPressure", Float::class.javaPrimitiveType)
                .invoke(b, if (action == MotionEvent.ACTION_UP) 0f else 1f)
            bClass.getMethod("setMajorAxisSize", Float::class.javaPrimitiveType).invoke(b, 1f)
            val ev = bClass.getMethod("build").invoke(b)!!
            touchscreen.javaClass.getMethod("sendTouchEvent", evClass).invoke(touchscreen, ev)
        }
    }

    private fun sendVirtualKey(dpad: Any, keyCode: Int, action: Int) {
        runCatching {
            val evClass = Class.forName("android.hardware.input.VirtualKeyEvent")
            val bClass = Class.forName("android.hardware.input.VirtualKeyEvent\$Builder")
            val b = bClass.getConstructor().newInstance()
            bClass.getMethod("setKeyCode", Int::class.javaPrimitiveType).invoke(b, keyCode)
            bClass.getMethod("setAction", Int::class.javaPrimitiveType).invoke(b, action)
            val ev = bClass.getMethod("build").invoke(b)!!
            dpad.javaClass.getMethod("sendKeyEvent", evClass).invoke(dpad, ev)
        }
    }

    /**
     * Android 10–17 off-screen trusted `DisplayManager` VirtualDisplay.
     * Always registered in global multi-display accessibility windows while staying 100% invisible.
     */
    private fun createDmOffscreenDisplay(shellCtx: Context): OffscreenDisplay {
        val dm = shellCtx.getSystemService(DisplayManager::class.java)
            ?: error("DisplayManager missing")
        val reader = ImageReader.newInstance(DISPLAY_W, DISPLAY_H, PixelFormat.RGBA_8888, 2)
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            VIRTUAL_DISPLAY_FLAG_TRUSTED
        val vDisplay = dm.createVirtualDisplay(
            "autoforge-bg-hu",
            DISPLAY_W,
            DISPLAY_H,
            DISPLAY_DPI,
            reader.surface,
            flags,
        ) ?: run {
            runCatching { reader.close() }
            error("DisplayManager.createVirtualDisplay returned null")
        }
        val displayId = vDisplay.display.displayId
        log("DM offscreen display created id=$displayId")
        return OffscreenDisplay(
            displayId = displayId,
            label = "dm[$displayId]",
            tap = { x, y -> injectTapOnDisplay(displayId, x, y) },
            sendKey = { code -> injectKeyOnDisplay(displayId, code) },
            close = {
                runCatching { vDisplay.release() }
                runCatching { reader.close() }
            },
        )
    }

    private fun injectTapOnDisplay(displayId: Int, x: Int, y: Int) {
        val injected = runCatching {
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            val up = MotionEvent.obtain(now, now + 40L, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0)
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                injectInputEvent(down, displayId)
                Thread.sleep(40L)
                injectInputEvent(up, displayId)
            } finally {
                down.recycle()
                up.recycle()
            }
            true
        }.getOrDefault(false)
        if (!injected) {
            exec("/system/bin/input", "-d", displayId.toString(), "tap", x.toString(), y.toString())
        }
    }

    private fun injectKeyOnDisplay(displayId: Int, keyCode: Int) {
        val injected = runCatching {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
            )
            val up = KeyEvent(
                now, now + 25L, KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
            )
            injectInputEvent(down, displayId)
            Thread.sleep(25L)
            injectInputEvent(up, displayId)
            true
        }.getOrDefault(false)
        if (!injected) {
            exec("/system/bin/input", "-d", displayId.toString(), "keyevent", keyCode.toString())
        }
    }

    @SuppressLint("PrivateApi")
    private fun injectInputEvent(event: InputEvent, displayId: Int) {
        event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
        val manager = runCatching {
            val global = Class.forName("android.hardware.input.InputManagerGlobal")
            global.getMethod("getInstance").invoke(null)!!
        }.getOrElse {
            val im = Class.forName("android.hardware.input.InputManager")
            im.getMethod("getInstance").invoke(null)!!
        }
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .invoke(manager, event, INJECT_ASYNC)
    }

    @SuppressLint("PrivateApi")
    private fun systemManager(
        context: Context,
        managerClass: String,
        serviceName: String,
        serviceInterface: String,
    ): Any {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, serviceName) as IBinder? ?: error("no $serviceName service")
        val service = Class.forName("$serviceInterface\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
        val ctor = Class.forName(managerClass).declaredConstructors
            .first { it.parameterTypes.size == 2 && it.parameterTypes[1] == Context::class.java }
        ctor.isAccessible = true
        return ctor.newInstance(service, context)
    }

    /**
     * 100% ZERO-CONNECT passive listener probe for `port`.
     *
     * CRITICAL: NEVER open a TCP client `Socket().connect()` to port 5277!
     * Android Auto's `DeveloperHeadUnitNetworkService` only serves a single client slot;
     * connecting and immediately closing consumes that slot and permanently wedges AA so
     * future `VERSION_REQUEST` reads time out (`os error 11`).
     *
     * Strategy:
     * 1. Read-only `/proc/net/tcp6` & `/proc/net/tcp` scan (zero bind, zero connect).
     * 2. Passive `ServerSocket` bind probe with `reuseAddress = false` across IPv4/IPv6
     *    loopback & wildcard (catches `BindException`, never connects to the server).
     */
    internal fun isPortListening(port: Int): Boolean {
        if (isPortListeningInProcNet(port)) return true
        val bindTargets = listOf(
            "127.0.0.1",
            "0.0.0.0",
            "::1",
            "::",
        )
        for (host in bindTargets) {
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: continue
            try {
                ServerSocket().use { s ->
                    s.reuseAddress = false
                    s.bind(InetSocketAddress(addr, port), 1)
                }
            } catch (_: BindException) {
                return true
            } catch (_: Throwable) {
                // Address family unavailable on this host; continue probing remaining addresses.
            }
        }
        return false
    }

    private fun isPortListeningInProcNet(port: Int): Boolean {
        for (path in listOf("/proc/net/tcp6", "/proc/net/tcp")) {
            val text = runCatching {
                val f = File(path)
                if (f.canRead()) f.readText() else null
            }.getOrNull() ?: continue
            if (parseProcNetTcpListening(text, port)) return true
        }
        return false
    }

    /**
     * Pure parser for Linux `/proc/net/tcp` and `/proc/net/tcp6` rows.
     * Matches local address ending in `:<4-hex-port>` with socket state `0A` (`TCP_LISTEN`).
     */
    internal fun parseProcNetTcpListening(procTable: String, port: Int): Boolean {
        if (port !in 1..65535) return false
        val hexSuffix = ":" + String.format(Locale.US, "%04X", port)
        for (rawLine in procTable.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("sl")) continue
            val cols = line.split(Regex("\\s+"))
            if (cols.size < 4) continue
            val localAddr = cols[1]
            val state = cols[3]
            if (state.equals("0A", ignoreCase = true) && localAddr.endsWith(hexSuffix, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun waitPortOpen(timeoutMs: Long, initialDelayMs: Long = 0L): Boolean {
        if (initialDelayMs > 0L) Thread.sleep(initialDelayMs)
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (isPortListening(AA_PORT)) return true
            Thread.sleep(180L)
        }
        return isPortListening(AA_PORT)
    }

    private fun waitPortClosed(timeoutMs: Long): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (!isPortListening(AA_PORT)) return true
            Thread.sleep(150L)
        }
        return !isPortListening(AA_PORT)
    }

    private fun exec(vararg argv: String): String = runCatching {
        val proc = ProcessBuilder(*argv).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor()
        out
    }.getOrElse { "exec-err: ${it.message}" }

    private fun log(msg: String) {
        println("BG: $msg")
    }
}
