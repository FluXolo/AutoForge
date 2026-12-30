package dev.caraalink.link

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.os.Build
import android.util.Log
import dev.caraalink.aa.AaReconnectBus
import dev.caraalink.aa.AaServiceDiscovery
import dev.caraalink.aa.AaSessionProbe
import dev.caraalink.aa.AaVideoDecoder
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.diagnostics.PerfStats
import dev.caraalink.nativebridge.CarSessionCallback
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import dev.caraalink.usb.UsbAccessoryConnection
import dev.caraalink.video.CarDisplay
import dev.caraalink.video.CarScreen
import dev.caraalink.video.CarVideoEncoder
import org.json.JSONObject

/**
 * Thin Kotlin wrapper over Rust `carlink-proto::CarSession` (`NativeBridge.carSession*`).
 * Owns Android MediaCodec H.264 encoder, virtual CarDisplay presentation, AA video decoder
 * view, GPS/network queries, and the AA stall/server-poll watchdogs.
 */
class CarSession(
    private val context: Context,
    private val accessory: UsbAccessory?,
    private val keepAndroidAuto: Boolean = false,
    private val onEnded: (String) -> Unit,
) {

    private val logger = DiagnosticLogger(context, "car-session")
    private var encoder: CarVideoEncoder? = null
    private val features = CarFeatures(context)
    private val display = CarDisplay(
        context,
        onOpenAa = { openAndroidAuto(forceAndroidAuto = true) },
        onOpenBetterAuto = { openBetterAutoCockpit() },
    )

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    private var usbConn: UsbAccessoryConnection? = null

    @Volatile
    private var released = false

    @Volatile
    private var autoLaunchedAa = false

    @Volatile
    private var openingAa = false

    @Volatile
    private var pollThread: Thread? = null

    @Volatile
    private var shizukuAutoRetried = false

    private val shizukuBinderListener = rikka.shizuku.Shizuku.OnBinderReceivedListener {
        if (released || shizukuAutoRetried) return@OnBinderReceivedListener
        val screen = display.screen
        val waiting = display.mode == CarDisplay.Mode.STATUS &&
            (screen == CarScreen.WAITING || screen == CarScreen.NOT_RESPONDING)
        if (waiting && dev.caraalink.aa.HeadUnitAutoStart.enabled(context) &&
            dev.caraalink.aa.HeadUnitAutoStart.isShizukuReady()
        ) {
            shizukuAutoRetried = true
            logger.log("Shizuku binder reconnected while waiting on AA -- automatically retrying silent server start!")
            main.post { if (!released) openAndroidAuto(forceAndroidAuto = true) }
        }
    }

    private var aaDecoder: AaVideoDecoder? = null
    @Volatile private var aaRenderSurface: android.view.Surface? = null
    @Volatile private var directPassthroughActive = false
    @Volatile private var directAaConfig: AaServiceDiscovery.Config? = null
    @Volatile private var carEncoderSize: Pair<Int, Int> = 0 to 0
    private val directPointers = LinkedHashMap<Int, Pair<Int, Int>>()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val aaWatchdog = android.os.Handler(android.os.Looper.getMainLooper())
    private var watchdogRestartStreak = 0
    private var serverSelfHealAttempts = 0
    private var inactiveSince = 0L
    private var statsAt = Triple(0L, 0L, 0L)
    private var statsLastMs = 0L
    private var statsLastBytes = 0L
    private val totalMirrorBytes = java.util.concurrent.atomic.AtomicLong(0L)
    private val totalMirrorDropped = java.util.concurrent.atomic.AtomicLong(0L)
    private val healthFinalized = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun startAuxSubsystems(linkType: String, initialCarName: String) {
        healthFinalized.set(false)
        statsLastMs = android.os.SystemClock.elapsedRealtime()
        statsLastBytes = 0L
        totalMirrorBytes.set(0L)
        totalMirrorDropped.set(0L)
        dev.caraalink.aa.AaAudioPlayer.resetUnderruns()
        val projLabel = when (AppSettings.projectionMode(context)) {
            AppSettings.ProjectionMode.BETTERAUTO_COCKPIT -> "BetterAuto Cockpit"
            AppSettings.ProjectionMode.BETTERAUTO_APP -> "BetterAuto App"
            AppSettings.ProjectionMode.ANDROID_AUTO -> "Android Auto"
        }
        val audioLabel = when {
            AppSettings.shizukuAudioRouter(context) -> "Shizuku 48kHz PCM Router"
            AppSettings.aaAudioRoute(context) == AppSettings.AaAudioRoute.LOSSLESS_PCM -> "Lossless 48kHz PCM"
            AppSettings.aaAudioRoute(context) == AppSettings.AaAudioRoute.BT_PREFERRED -> "Bluetooth A2DP"
            AppSettings.aaAudioRoute(context) == AppSettings.AaAudioRoute.DEVICE_ONLY -> "Device AAC"
            else -> "Phone Direct"
        }
        dev.caraalink.diagnostics.DriveHealthStore.beginDrive(
            context = context,
            carName = initialCarName,
            linkType = linkType,
            projectionMode = projLabel,
            audioMode = audioLabel,
        )
        dev.caraalink.aa.DayNightController.start(context)
        dev.caraalink.audio.ShizukuAudioRouter.startIfEnabled(context)
        dev.caraalink.obd.ObdManager.autoConnectIfEnabled(context)
    }

    private fun createNativeSession(): Long {
        val metrics = context.resources.displayMetrics
        val deviceJson = JSONObject().apply {
            put("brand", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("osVersion", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("displayWidthPx", metrics.widthPixels)
            put("displayHeightPx", metrics.heightPixels)
        }.toString()

        return NativeBridge.carSessionCreate(
            deviceJson,
            object : CarSessionCallback {
                override fun onLog(line: String) = logger.log(line)

                override fun onLogBytes(dir: String, bytes: ByteArray) =
                    logger.logBytes(dir, bytes, bytes.size)

                override fun isVerboseLogging(): Boolean = AppSettings.verboseLogging(context)

                override fun getVideoBitrateKbps(): Int = AppSettings.videoBitrateKbps(context)

                override fun getVideoFpsPreference(): Int = AppSettings.frameRate(context)

                override fun isAdaptiveBitrateEnabled(): Boolean = AppSettings.adaptiveBitrate(context)

                override fun queryGpsJson(): ByteArray =
                    features.replyBody(CarFeatures.QUERY_GPS) ?: ByteArray(0)

                override fun checkNetworkJson(): ByteArray =
                    features.replyBody(CarFeatures.CHECK_NETWORK) ?: ByteArray(0)

                override fun onClientInfo(carBrand: String?, carModel: String?, carId: String?) {
                    val effectiveId = carId?.takeIf { it.isNotBlank() }
                        ?: accessory?.let { "${it.manufacturer}:${it.model}" }
                        ?: carModel?.takeIf { it.isNotBlank() }
                        ?: carBrand?.takeIf { it.isNotBlank() }
                    val fallback = accessory?.let { "${it.manufacturer} ${it.model}".trim() }
                    val resolvedName = dev.caraalink.settings.CarProfiles.resolveDisplayName(
                        context,
                        effectiveId,
                        carBrand,
                        carModel,
                        fallback,
                    )
                    if (AppSettings.autoApplyCarProfile(context) && effectiveId != null) {
                        val applied = dev.caraalink.settings.CarProfiles.autoApplyForCar(context, effectiveId, resolvedName)
                        if (applied != null) logger.log("Auto-applied car profile '$applied' for '$resolvedName'")
                    }
                    dev.caraalink.diagnostics.DriveHealthStore.updateMetadata(carName = resolvedName)
                    ConnectionStateHolder.update {
                        val attached = if (it.phase == ConnectionPhase.DISCONNECTED || it.phase == ConnectionPhase.ERROR) {
                            ConnectionPhase.ATTACHED
                        } else {
                            it.phase
                        }
                        it.copy(
                            carName = resolvedName ?: it.carName,
                            carModel = (carModel ?: carBrand)?.takeIf { s -> s.isNotBlank() } ?: it.carModel,
                            carId = effectiveId ?: it.carId,
                            phase = attached,
                            lastError = null,
                        )
                    }
                }

                override fun onConfigureEncoder(width: Int, height: Int, fps: Int, bitRate: Int) {
                    val handle = nativeHandle
                    if (handle == 0L || released) return
                    carEncoderSize = width to height
                    encoder?.release()
                    encoder = null
                    // True Hardware Dongle Mode (Zero-Recode Direct H.264 Passthrough):
                    // Never instantiate MediaCodec encoder or VirtualDisplay on the Spare Phone
                    // (except when Built-in BetterAuto Cockpit is explicitly selected locally).
                    val useBuiltInCockpit =
                        AppSettings.projectionMode(context) == AppSettings.ProjectionMode.BETTERAUTO_COCKPIT &&
                            AppSettings.deviceRole(context) != AppSettings.DeviceRole.CAR_DONGLE
                    if (!useBuiltInCockpit && AppSettings.effectiveVideoPassthrough(context)) {
                        directPassthroughActive = true
                        NativeBridge.carSessionMarkEncoderReady(handle, true)
                        logger.log("Zero-Recode Dongle Mode: skipped local MediaCodec encoder (${width}x$height @ ${fps}fps)")
                        if (!autoLaunchedAa) {
                            autoLaunchedAa = true
                            openAndroidAuto()
                        }
                        return
                    }
                    val powerSave = dev.caraalink.service.PowerSaveGuard.isPowerSaveActive(context)
                    val (effectiveFps, effectiveBitRate) = dev.caraalink.service.PowerSaveGuard.safeEncoderParams(
                        requestedFps = fps,
                        requestedBitRateBps = bitRate,
                        powerSaveActive = powerSave,
                    )
                    if (powerSave && (effectiveFps != fps || effectiveBitRate != bitRate)) {
                        logger.log(
                            "Power Saving Mode active -- throttling encoder ${fps}fps/${bitRate / 1000}kbps -> " +
                                "${effectiveFps}fps/${effectiveBitRate / 1000}kbps to prevent CPU stall",
                        )
                    }
                    val enc = CarVideoEncoder(
                        width,
                        height,
                        effectiveFps,
                        effectiveBitRate,
                        highProfile = AppSettings.h264HighProfile(context),
                        onFrame = { data, isConfig, isKey ->
                            val h = nativeHandle
                            if (h != 0L) {
                                NativeBridge.carSessionOnEncodedFrame(h, data, isConfig, isKey)
                            }
                        },
                        log = logger::log,
                        onFatalError = {
                            main.post {
                                if (!released && nativeHandle != 0L && !directPassthroughActive) {
                                    logger.log("recreating video encoder after hardware codec error")
                                    onConfigureEncoder(width, height, fps, bitRate)
                                }
                            }
                        },
                    )
                    try {
                        enc.start()
                    } catch (e: Exception) {
                        logger.log("encoder start failed: $e")
                        NativeBridge.carSessionMarkEncoderReady(handle, false)
                        return
                    }
                    encoder = enc
                    NativeBridge.carSessionMarkEncoderReady(handle, true)
                    display.attach(enc.inputSurface, width, height)
                    if (!autoLaunchedAa) {
                        autoLaunchedAa = true
                        openAndroidAuto()
                    }
                }

                override fun onUpdateBitrate(bitRateBps: Int) {
                    encoder?.updateBitrate(bitRateBps)
                }

                override fun onRequestKeyFrame() {
                    dev.caraalink.diagnostics.DriveHealthStore.incKeyframes()
                    if (directPassthroughActive) {
                        AaSessionProbe.active?.requestKeyFrame()
                    } else {
                        encoder?.requestKeyFrame()
                    }
                }

                override fun onDisplayTouch(action: Int, x: Float, y: Float) {
                    if (directPassthroughActive) {
                        sendDirectSingleTouch(action, x, y)
                    } else {
                        display.touch(action, x, y)
                    }
                }

                override fun onDisplayMultiTouch(ids: IntArray, actions: IntArray, xs: FloatArray, ys: FloatArray) {
                    if (directPassthroughActive) {
                        sendDirectMultiTouch(ids, actions, xs, ys)
                    } else {
                        display.multiTouch(ids, actions, xs, ys)
                    }
                }

                override fun onDisplayRedraw() {
                    display.redraw()
                }

                override fun onCarKey(androidKeyCode: Int) {
                    if (display.mode == CarDisplay.Mode.BETTERAUTO) {
                        display.dispatchKey(androidKeyCode)
                    } else {
                        AaSessionProbe.active?.sendKey(androidKeyCode)
                    }
                }

                override fun onCloseAa() {
                    closeAa()
                }

                override fun onStreaming() {
                    ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }
                }

                override fun onTransportClosed(reason: String) {
                    this@CarSession.onTransportClosed(reason)
                }

                override fun onMirrorFrameStats(size: Int) {
                    totalMirrorBytes.addAndGet(size.toLong().coerceAtLeast(0L))
                    PerfStats.recordMirrorFrame(size)
                }

                override fun onMirrorFrameDropped(count: Long) {
                    if (count > 0L) totalMirrorDropped.addAndGet(count)
                    PerfStats.addMirrorDropped(count)
                }
            },
        )
    }

    fun start(): Boolean {
        val acc = accessory ?: return false
        val conn = UsbAccessoryConnection.open(context, acc) ?: run {
            logger.log("openAccessory() returned null")
            return false
        }
        logger.log("Opened accessory ${acc.manufacturer}/${acc.model} | ${dev.caraalink.service.PowerSaveGuard.snapshot(context).logLine()}")
        shizukuAutoRetried = false
        runCatching { rikka.shizuku.Shizuku.addBinderReceivedListener(shizukuBinderListener) }
        ConnectionStateHolder.update {
            val carId = "${acc.manufacturer}:${acc.model}"
            val resolved = dev.caraalink.settings.CarProfiles.resolveDisplayName(
                context, carId, acc.manufacturer, acc.model, "${acc.manufacturer} ${acc.model}",
            )
            it.copy(
                phase = ConnectionPhase.ATTACHED,
                accessoryManufacturer = acc.manufacturer,
                accessoryModel = acc.model,
                carId = carId,
                carName = resolved ?: it.carName,
                carModel = acc.model,
                lastError = null,
            )
        }
        features.start()
        val earlyCarId = "${acc.manufacturer}:${acc.model}"
        val earlyName = dev.caraalink.settings.CarProfiles.resolveDisplayName(
            context, earlyCarId, acc.manufacturer, acc.model, "${acc.manufacturer} ${acc.model}",
        )
        if (AppSettings.autoApplyCarProfile(context)) {
            val applied = dev.caraalink.settings.CarProfiles.autoApplyForCar(context, earlyCarId, earlyName)
            if (applied != null) logger.log("Early-applied car profile '$applied' for '$earlyName'")
        }
        val handle = createNativeSession()
        if (handle == 0L) {
            conn.close()
            return false
        }
        nativeHandle = handle
        usbConn = conn
        val isQd = acc.manufacturer == QD_MANUFACTURER
        dev.caraalink.aa.HeadUnitAutoStart.carConnected(this)
        if (!NativeBridge.carSessionStartCableIo(handle, isQd, conn.toIoBridge())) {
            dev.caraalink.aa.HeadUnitAutoStart.carGone(context, this, stopServer = false)
            usbConn = null
            conn.close()
            NativeBridge.carSessionDestroy(handle)
            nativeHandle = 0L
            return false
        }
        startAuxSubsystems(
            linkType = if (isQd) "USB Cable (QDLink)" else "USB Cable (CarbitLink)",
            initialCarName = earlyName ?: "${acc.manufacturer} ${acc.model}",
        )
        return true
    }

    fun startWireless() {
        features.start()
        val handle = createNativeSession()
        if (handle == 0L) return
        nativeHandle = handle
        dev.caraalink.aa.HeadUnitAutoStart.carConnected(this)
        startAuxSubsystems(
            linkType = "CarbitLink Wi-Fi Direct",
            initialCarName = ConnectionStateHolder.snapshot.carName ?: "Wireless Car",
        )
        NativeBridge.carSessionStartWireless(handle)
    }

    fun startWirelessQd() {
        features.start()
        val handle = createNativeSession()
        if (handle == 0L) return
        nativeHandle = handle
        dev.caraalink.aa.HeadUnitAutoStart.carConnected(this)
        startAuxSubsystems(
            linkType = "QDLink 2.4 GHz Wi-Fi",
            initialCarName = ConnectionStateHolder.snapshot.carName ?: "Wireless Car",
        )
        NativeBridge.carSessionStartWirelessQd(handle)
    }

    fun restartAndroidAuto(forceRestartServer: Boolean = false) {
        if (released) return
        val needsServerReset = forceRestartServer || AaSessionProbe.active?.hasReceivedVideo != true
        logger.log("restartAndroidAuto requested by user (forceRestartServer=$needsServerReset)")
        directPassthroughActive = false
        directAaConfig = null
        serverSelfHealAttempts = 0
        synchronized(directPointers) { directPointers.clear() }
        aaWatchdog.removeCallbacksAndMessages(null)
        AaSessionProbe.active?.stop()
        aaDecoder?.stop()
        aaDecoder = null
        main.post {
            if (!released) openAndroidAuto(forceAndroidAuto = true, forceRestartServer = needsServerReset)
        }
    }

    private fun closeAa() {
        directPassthroughActive = false
        synchronized(directPointers) { directPointers.clear() }
        aaWatchdog.removeCallbacksAndMessages(null)
        AaSessionProbe.active?.stop()
        display.showStatus(CarScreen.CLOSED)
    }

    private fun onTransportClosed(reason: String) {
        Log.i(TAG, "transport closed: $reason")
        releaseResources()
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = reason) }
        onEnded(reason)
    }

    fun stop() {
        val h = nativeHandle
        if (h != 0L) {
            NativeBridge.carSessionStop(h)
        } else {
            releaseResources()
        }
    }

    private fun releaseResources() {
        released = true
        runCatching { rikka.shizuku.Shizuku.removeBinderReceivedListener(shizukuBinderListener) }
        if (healthFinalized.compareAndSet(false, true)) {
            dev.caraalink.diagnostics.DriveHealthStore.finishDrive(context)
        }
        dev.caraalink.aa.DayNightController.stop()
        dev.caraalink.audio.ShizukuAudioRouter.stop()
        if (AppSettings.obdAutoConnect(context) &&
            dev.caraalink.obd.ObdManager.snapshot.value.state != dev.caraalink.obd.ObdManager.State.DEMO
        ) {
            dev.caraalink.obd.ObdManager.stop()
        }
        aaWatchdog.removeCallbacksAndMessages(null)
        pollThread?.interrupt()
        pollThread = null
        AndroidAutoServer.cancelNeedsTap(context)
        AaReconnectBus.onVideoSettingsChanged = null
        dev.caraalink.aa.HeadUnitAutoStart.carGone(context, this, stopServer = !keepAndroidAuto)
        if (!keepAndroidAuto) AaSessionProbe.active?.stop()
        aaDecoder?.stop()
        aaDecoder = null
        main.post { features.stop() }
        encoder?.release()
        encoder = null
        display.release()
        usbConn?.close()
        usbConn = null
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) {
            NativeBridge.carSessionDestroy(h)
        }
    }

    private fun openBetterAutoCockpit() {
        if (released) return
        logger.log("Opening Built-in BetterAuto Cockpit directly on car display (zero AA server needed)")
        dev.caraalink.diagnostics.DriveHealthStore.updateMetadata(projectionMode = "BetterAuto Cockpit")
        pollThread?.interrupt()
        pollThread = null
        aaWatchdog.removeCallbacksAndMessages(null)
        AaSessionProbe.active?.stop()
        AndroidAutoServer.cancelNeedsTap(context)
        openingAa = false
        display.showBetterAuto(
            onSwitchToAa = {
                logger.log("Driver requested live switch from BetterAuto Cockpit -> Android Auto")
                openAndroidAuto(forceAndroidAuto = true)
            },
        )
    }

    private fun openAndroidAuto(forceAndroidAuto: Boolean = false, forceRestartServer: Boolean = false) {
        if (released) return
        val projMode = AppSettings.projectionMode(context)
        if (!forceAndroidAuto &&
            projMode == AppSettings.ProjectionMode.BETTERAUTO_COCKPIT &&
            AppSettings.deviceRole(context) != AppSettings.DeviceRole.CAR_DONGLE
        ) {
            openBetterAutoCockpit()
            return
        }
        if (!forceRestartServer && AaSessionProbe.active != null) {
            showAaSurface()
            return
        }
        synchronized(this) {
            if (openingAa) {
                logger.log("openAndroidAuto: already opening -- ignoring concurrent call")
                return
            }
            openingAa = true
        }
        if (display.mode != CarDisplay.Mode.AA) {
            display.showStatus(CarScreen.STARTING)
        }
        if (AppSettings.deviceRole(context) == AppSettings.DeviceRole.CAR_DONGLE) {
            openAndroidAutoViaRelay()
            return
        }
        val companionMode = !forceAndroidAuto && projMode == AppSettings.ProjectionMode.BETTERAUTO_APP
        logger.log("openAndroidAuto: checking 127.0.0.1:5277 before starting (companionBetterAuto=$companionMode, forceRestartServer=$forceRestartServer)")
        Thread({
            try {
                var startedViaShizuku = false
                if (forceRestartServer && !companionMode && dev.caraalink.aa.HeadUnitAutoStart.isShizukuReady()) {
                    display.updateAaStatus(context.getString(dev.caraalink.R.string.car_self_healing_aa))
                    startedViaShizuku = dev.caraalink.aa.HeadUnitAutoStart.restartCleanly(context)
                }
                if (!AndroidAutoServer.isRunning()) {
                    display.updateAaStatus(context.getString(dev.caraalink.R.string.car_starting_aa_server))
                    startedViaShizuku = if (companionMode) {
                        dev.caraalink.aa.HeadUnitAutoStart.startBetterAutoCompanion(context)
                    } else {
                        dev.caraalink.aa.HeadUnitAutoStart.start(context)
                    }
                    if (!startedViaShizuku && !AndroidAutoServer.isRunning()) {
                        logger.log("openAndroidAuto: server not listening -- waiting for driver or unlock")
                        main.post {
                            if (released) return@post
                            display.showStatus(CarScreen.WAITING)
                            AndroidAutoServer.notifyNeedsTap(context)
                            startServerPoll(SERVER_POLL_MS)
                        }
                        return@Thread
                    }
                }
                if (startedViaShizuku) Thread.sleep(250)
                if (!mayAutoOpenAa(released, display.screen)) {
                    logger.log("openAndroidAuto: unplugged or closed while starting -- not opening")
                    return@Thread
                }
                display.updateAaStatus(context.getString(dev.caraalink.R.string.car_connecting_aa))
                logger.log("openAndroidAuto: starting AA session probe")
                val probe = AaSessionProbe(context)
                probe.onEstablished = {
                    serverSelfHealAttempts = 0
                    AndroidAutoServer.cancelNeedsTap(context)
                }
                probe.onServerUnresponsive = { main.post { onAaServerUnresponsive() } }
                probe.onGaveUp = { main.post { onAaNotResponding() } }
                probe.start()
                main.post { if (!released) showAaSurface() }
            } catch (t: Throwable) {
                logger.log("openAndroidAuto unexpected error: $t")
                main.post { if (!released) onAaNotResponding() }
            } finally {
                openingAa = false
            }
        }, "AA-server-check").start()
    }

    private fun openAndroidAutoViaRelay() {
        logger.log("openAndroidAuto: Car Dongle mode -- checking Auto-Pilot Reverse Relay & Classic Hotspot Relay")
        Thread({
            try {
                var targetHost: String? = null
                var targetPort = 0
                var targetLabel = "Main Phone"
                var usePin = true
                var startedFallbackAutoPilot = false
                while (!released && mayAutoOpenAa(released, display.screen)) {
                    val nativeWaaPort = dev.caraalink.relay.WirelessAaRfcommResponder.connectedLocalAaPort()
                    if (nativeWaaPort > 0) {
                        targetHost = "127.0.0.1"
                        targetPort = nativeWaaPort
                        targetLabel = "Native Wireless AA"
                        usePin = false
                        break
                    }
                    val reversePort = dev.caraalink.relay.AutoPilotWireless.dongleLocalAaPort()
                    if (reversePort > 0) {
                        targetHost = "127.0.0.1"
                        targetPort = reversePort
                        targetLabel = "Auto-Pilot"
                        usePin = false
                        break
                    }
                    val found = dev.caraalink.relay.RelayManager.discoverHost(context, 1_200L)
                    if (found != null) {
                        targetHost = found.ip
                        targetPort = found.port
                        targetLabel = "Relay (${found.name})"
                        usePin = true
                        break
                    }
                    // If Classic Hotspot Relay wasn't reachable and Auto-Pilot isn't running yet, start it now!
                    if (!startedFallbackAutoPilot && AppSettings.autoPilotEnabled(context) &&
                        !dev.caraalink.relay.AutoPilotWireless.isDongleActive()
                    ) {
                        startedFallbackAutoPilot = true
                        dev.caraalink.relay.AutoPilotWireless.startDongleAutoPilot(context)
                    }
                    Thread.sleep(400)
                }
                val hostIp = targetHost
                if (hostIp == null || targetPort <= 0 || !mayAutoOpenAa(released, display.screen)) {
                    return@Thread
                }
                if (usePin) {
                    // Connected via Classic Hotspot Relay: immediately shut down competing LocalOnlyHotspot,
                    // BLE beacon, and Classic BT RFCOMM offers so 100% of 2.4 GHz airtime goes to AA video!
                    dev.caraalink.relay.AutoPilotWireless.pauseForClassicRelay(context)
                }
                logger.log("openAndroidAuto: connecting via $targetLabel at $hostIp:$targetPort")
                ConnectionStateHolder.update { it.copy(wirelessProtocol = targetLabel) }
                val probe = AaSessionProbe(
                    context,
                    AaSessionProbe.Config(
                        host = hostIp,
                        port = targetPort,
                        maxAttempts = 3,
                        retryDelayMs = 1_000L,
                        relayPin = if (usePin) AppSettings.relayPin(context) else null,
                    ),
                )
                probe.onEstablished = {
                    serverSelfHealAttempts = 0
                    AndroidAutoServer.cancelNeedsTap(context)
                }
                probe.onServerUnresponsive = {
                    main.post {
                        if (!released && mayAutoOpenAa(released, display.screen)) {
                            logger.log("Relay AA server unresponsive -- retrying discovery")
                            onAaNotResponding()
                        }
                    }
                }
                probe.onGaveUp = {
                    main.post {
                        if (!released && mayAutoOpenAa(released, display.screen)) {
                            logger.log("Relay AA probe gave up -- retrying discovery")
                            onAaNotResponding()
                        }
                    }
                }
                probe.start()
                main.post { if (!released) showAaSurface() }
            } catch (t: Throwable) {
                logger.log("openAndroidAutoViaRelay unexpected error: $t")
            } finally {
                openingAa = false
            }
        }, "AA-relay-discover").start()
    }

    /**
     * Automatically recovers when local `127.0.0.1:5277` accepts TCP connections but sends
     * zero bytes to `VERSION_REQUEST` twice in a row (wedged/zombie Android Auto server).
     */
    private fun onAaServerUnresponsive() {
        if (!mayAutoOpenAa(released, display.screen)) return
        if (AppSettings.deviceRole(context) == AppSettings.DeviceRole.CAR_DONGLE) {
            onAaNotResponding()
            return
        }
        if (serverSelfHealAttempts < MAX_SERVER_SELF_HEALS && dev.caraalink.aa.HeadUnitAutoStart.isShizukuReady()) {
            serverSelfHealAttempts++
            PerfStats.incAaReconnects()
            dev.caraalink.diagnostics.DriveHealthStore.incAaReconnects()
            logger.log(
                "AA server wedged on 127.0.0.1:5277 -- automatic silent Shizuku self-heal " +
                    "($serverSelfHealAttempts/$MAX_SERVER_SELF_HEALS)",
            )
            display.updateAaStatus(context.getString(dev.caraalink.R.string.car_self_healing_aa))
            openAndroidAuto(forceAndroidAuto = true, forceRestartServer = true)
            return
        }
        logger.log("AA server unresponsive and self-heal unavailable/exhausted ($serverSelfHealAttempts/$MAX_SERVER_SELF_HEALS)")
        onAaNotResponding()
    }

    private fun onAaNotResponding() {
        if (!mayAutoOpenAa(released, display.screen)) return
        logger.log("AA handshake retries used up -- server not responding")
        if (AppSettings.deviceRole(context) == AppSettings.DeviceRole.CAR_DONGLE) {
            aaWatchdog.postDelayed({
                if (!released && AaSessionProbe.active == null && mayAutoOpenAa(released, display.screen)) {
                    openAndroidAuto()
                }
            }, 2_500L)
            return
        }
        display.showStatus(CarScreen.NOT_RESPONDING)
        AndroidAutoServer.notifyNeedsTap(context, notResponding = true)
        startServerPoll(NOT_RESPONDING_RETRY_MS)
    }

    private fun startServerPoll(intervalMs: Long) {
        if (released || pollThread?.isAlive == true) return
        pollThread = Thread({
            try {
                while (true) {
                    Thread.sleep(intervalMs)
                    val screen = display.screen
                    val waiting = screen == CarScreen.WAITING || screen == CarScreen.NOT_RESPONDING
                    if (display.mode != CarDisplay.Mode.STATUS || !waiting) return@Thread
                    if (AndroidAutoServer.shouldAutoOpen(screen, AndroidAutoServer.isRunning())) {
                        main.post {
                            if (!released && display.mode == CarDisplay.Mode.STATUS &&
                                AndroidAutoServer.shouldAutoOpen(display.screen, true)
                            ) {
                                openAndroidAuto()
                            }
                        }
                        return@Thread
                    }
                    // Cold-boot / USB-AOA adbd-restart recovery: if Shizuku wasn't ready on
                    // initial attach (e.g. adbd bounced when switching to AOA) and just came
                    // back online seconds later, automatically trigger silent start without
                    // requiring any manual tap from the driver!
                    if (!shizukuAutoRetried &&
                        AppSettings.deviceRole(context) != AppSettings.DeviceRole.CAR_DONGLE &&
                        dev.caraalink.aa.HeadUnitAutoStart.enabled(context) &&
                        dev.caraalink.aa.HeadUnitAutoStart.isShizukuReady()
                    ) {
                        shizukuAutoRetried = true
                        logger.log("startServerPoll: Shizuku is now ready -- auto-starting AA server silently")
                        main.post {
                            if (!released && display.mode == CarDisplay.Mode.STATUS) {
                                openAndroidAuto(forceAndroidAuto = true)
                            }
                        }
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "AA-server-poll").also { it.isDaemon = true; it.start() }
    }

    private fun logStats() {
        val h = nativeHandle
        if (h == 0L) return
        val snap = NativeBridge.carSessionStatsSnapshot(h)
        if (snap.size < 5) return
        val frameRequests = snap[0]
        val framesSent = snap[1]
        val framesEncoded = snap[2]
        val pullQueueSize = snap[3]
        val pendingRequests = snap[4]
        val (req, sent, enc) = statsAt
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val elapsedMs = (nowMs - statsLastMs).coerceAtLeast(1L)
        val curBytes = totalMirrorBytes.get()
        val deltaBytes = (curBytes - statsLastBytes).coerceAtLeast(0L)
        val deltaSent = (framesSent - sent).coerceAtLeast(0L)
        val kbps = deltaBytes * 8.0 / elapsedMs
        val fps = deltaSent * 1000.0 / elapsedMs
        val underruns = dev.caraalink.audio.ShizukuAudioRouter.underrunCount() +
            dev.caraalink.aa.AaAudioPlayer.lastUnderruns
        dev.caraalink.diagnostics.DriveHealthStore.recordTick(
            context = context,
            framesEncoded = framesEncoded,
            framesSent = framesSent,
            framesDropped = totalMirrorDropped.get(),
            bitrateKbps = kbps,
            fps = fps,
            audioUnderruns = underruns,
        )
        statsLastMs = nowMs
        statsLastBytes = curBytes
        logger.log(
            "stats 5s: requests=${frameRequests - req} sent=$deltaSent encoded=${framesEncoded - enc} " +
                "queued=$pullQueueSize pending=$pendingRequests | ${PerfStats.summary()}",
        )
        statsAt = Triple(frameRequests, framesSent, framesEncoded)
    }

    private val aaWatchdogTick = object : Runnable {
        override fun run() {
            logStats()
            val probe = AaSessionProbe.active
            if (display.mode == CarDisplay.Mode.AA || directPassthroughActive) {
                if (probe == null) {
                    logger.log("AA watchdog: session ended on its own -- showing Closed")
                    watchdogRestartStreak = 0
                    directPassthroughActive = false
                    display.showStatus(CarScreen.CLOSED)
                } else {
                    val staleMs = System.currentTimeMillis() - probe.lastVideoFrameAt
                    if (probe.isConnectionActive) inactiveSince = 0L
                    if (probe.hasReceivedVideo && !probe.isConnectionActive) {
                        val now = System.currentTimeMillis()
                        if (inactiveSince == 0L) inactiveSince = now
                        if (lostServer(connectionActive = false, inactiveForMs = now - inactiveSince)) {
                            logger.log("AA watchdog: no connection for ${now - inactiveSince}ms -- server lost")
                            inactiveSince = 0L
                            probe.stop()
                            if (mayAutoOpenAa(released, display.screen)) openAndroidAuto()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    if (!probe.hasReceivedVideo) {
                        val startupMs = staleMs
                        if (startupMs > AA_WATCHDOG_STARTUP_MS) {
                            logger.log("AA watchdog: no video after ${startupMs}ms startup grace -- not responding")
                            PerfStats.incAaReconnects()
                            dev.caraalink.diagnostics.DriveHealthStore.incAaReconnects()
                            probe.stop()
                            onAaNotResponding()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    val stallThreshold = (AA_WATCHDOG_STALL_MS * (1 shl watchdogRestartStreak.coerceAtMost(3)))
                        .coerceAtMost(AA_WATCHDOG_STALL_MAX_MS)
                    val silentMs = System.currentTimeMillis() - probe.lastMessageAt
                    if (staleMs >= AA_WATCHDOG_CHECK_MS) probe.ping()
                    if (aaStalled(silentMs, staleMs, stallThreshold)) {
                        logger.log(
                            "AA watchdog: no video frame in ${staleMs}ms, silent for ${silentMs}ms (threshold ${stallThreshold}ms, " +
                                "streak $watchdogRestartStreak) -- restarting session",
                        )
                        PerfStats.incAaReconnects()
                        dev.caraalink.diagnostics.DriveHealthStore.incAaReconnects()
                        watchdogRestartStreak++
                        probe.stop()
                        if (mayAutoOpenAa(released, display.screen)) openAndroidAuto()
                    } else if (staleMs < AA_WATCHDOG_CHECK_MS) {
                        watchdogRestartStreak = 0
                    }
                }
            }
            aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
        }
    }

    private fun showAaSurface() {
        aaWatchdog.removeCallbacks(aaWatchdogTick)
        aaWatchdog.postDelayed(aaWatchdogTick, AA_WATCHDOG_CHECK_MS)
        AaReconnectBus.onVideoSettingsChanged = {
            logger.log("AA video settings changed -- reconnecting session")
            aaWatchdog.removeCallbacks(aaWatchdogTick)
            AaSessionProbe.active?.stop()
            aaWatchdog.postDelayed({ if (mayAutoOpenAa(released, display.screen)) openAndroidAuto() }, 1500)
        }
        val config = AaServiceDiscovery.configFromSettings(context)
        val fillMode = AppSettings.aaFillMode(context)
        logger.log(
            "AA config: resolution=${config.resolution.width}x${config.resolution.height} " +
                "fps=${config.frameRate} density=${config.density} " +
                "widthMargin=${config.widthMargin} heightMargin=${config.heightMargin} " +
                "autoCrop=${AppSettings.aaAutoCrop(context)} fillMode=$fillMode " +
                "carScreen=${CarScreenInfo.width}x${CarScreenInfo.height}",
        )
        val myProbe = AaSessionProbe.active
        directAaConfig = config
        val passthrough = AppSettings.effectiveVideoPassthrough(context)
        if (passthrough) {
            directPassthroughActive = true
            logger.log("AA video mode: Zero-Recode Direct H.264 Passthrough (${config.resolution.width}x${config.resolution.height})")
            myProbe?.attachVideoSink { _, nal -> handleDirectPassthroughFrame(nal) }
            // Zero VirtualDisplay, zero AaVideoDecoder, zero CarVideoEncoder!
            return
        }
        var presentationDecoder: AaVideoDecoder? = null
        var presentationSurface: android.view.Surface? = null
        display.showAa(
            videoWidth = config.resolution.width,
            videoHeight = config.resolution.height,
            widthMargin = config.widthMargin,
            heightMargin = config.heightMargin,
            onSurface = { surface ->
                if (passthrough) {
                    if (surface == null && display.mode != CarDisplay.Mode.AA && AaSessionProbe.active === myProbe) {
                        myProbe?.stop()
                    }
                    return@showAa
                }
                if (surface != null) {
                    presentationSurface = surface
                    aaRenderSurface = surface
                    presentationDecoder = startAaDecoder(config.resolution.width, config.resolution.height, surface, myProbe)
                } else {
                    if (display.mode != CarDisplay.Mode.AA && AaSessionProbe.active === myProbe) {
                        myProbe?.stop()
                    }
                    // Stop ONLY this presentation's decoder so a departing presentation can NEVER
                    // tear down a newly attached replacement presentation's decoder/surface!
                    val oldDec = presentationDecoder
                    presentationDecoder = null
                    oldDec?.stop()
                    if (aaDecoder === oldDec) aaDecoder = null
                    if (aaRenderSurface === presentationSurface) aaRenderSurface = null
                    presentationSurface = null
                }
            },
            onTouch = { pointers, actionIndex, action ->
                AaSessionProbe.active?.sendTouch(pointers, actionIndex, action)
            },
            onRestartAa = {
                restartAndroidAuto(forceRestartServer = true)
            },
            onOpenBetterAuto = {
                openBetterAutoCockpit()
            },
        )
    }

    private fun startAaDecoder(
        videoWidth: Int,
        videoHeight: Int,
        surface: android.view.Surface,
        probe: AaSessionProbe?,
    ): AaVideoDecoder? {
        aaDecoder?.stop()
        val dec = AaVideoDecoder(
            videoWidth,
            videoHeight,
            onFrameDropped = { probe?.requestKeyFrame() },
            onFatalError = {
                main.post {
                    val activeSurface = aaRenderSurface
                    if (!released && !directPassthroughActive && activeSurface != null && activeSurface.isValid) {
                        logger.log("recreating AA video decoder after hardware codec error")
                        startAaDecoder(videoWidth, videoHeight, activeSurface, AaSessionProbe.active)
                        AaSessionProbe.active?.requestKeyFrame()
                    }
                }
            },
        )
        return runCatching { dec.start(surface) }
            .onFailure { logger.log("AA video decoder start failed: $it") }
            .map {
                aaDecoder = dec
                probe?.attachVideoSink { ts, nal -> aaDecoder?.feed(ts, nal) }
                dec
            }
            .getOrNull()
    }

    private fun handleDirectPassthroughFrame(nal: ByteArray) {
        val h = nativeHandle
        if (h == 0L || released || nal.isEmpty()) return
        if (!directPassthroughActive) {
            directPassthroughActive = true
            main.post {
                encoder?.release()
                encoder = null
            }
            NativeBridge.carSessionMarkEncoderReady(h, true)
            logger.log("Direct H.264 Passthrough active (${nal.size}B first frame)")
        }
        val (cfg, frm, hasKey) = splitAnnexBNals(nal)
        if (cfg != null) {
            NativeBridge.carSessionOnEncodedFrame(h, cfg, isConfig = true, isKey = false)
        }
        if (frm != null) {
            NativeBridge.carSessionOnEncodedFrame(h, frm, isConfig = false, isKey = hasKey)
        }
    }

    private fun splitAnnexBNals(data: ByteArray): Triple<ByteArray?, ByteArray?, Boolean> {
        val starts = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i + 3 <= data.size) {
            if (i + 4 <= data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            ) {
                starts.add(i to 4)
                i += 4
            } else if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                starts.add(i to 3)
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) {
            return Triple(null, data, false)
        }
        val cfg = java.io.ByteArrayOutputStream()
        val frm = java.io.ByteArrayOutputStream()
        var hasKey = false
        for (idx in starts.indices) {
            val (pos, scLen) = starts[idx]
            val end = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
            val hdrIdx = pos + scLen
            if (hdrIdx >= end) continue
            val nalType = data[hdrIdx].toInt() and 0x1F
            if (nalType == 7 || nalType == 8) {
                cfg.write(data, pos, end - pos)
            } else {
                if (nalType == 5) hasKey = true
                frm.write(data, pos, end - pos)
            }
        }
        val cfgBytes = cfg.toByteArray().takeIf { it.isNotEmpty() }
        val frmBytes = frm.toByteArray().takeIf { it.isNotEmpty() }
        return Triple(cfgBytes, frmBytes, hasKey)
    }

    private fun sendDirectSingleTouch(action: Int, x: Float, y: Float) {
        val cfg = directAaConfig ?: return
        val (vw, vh) = carEncoderSize
        if (vw <= 0 || vh <= 0) return
        val pt = NativeBridge.mapAaTouch(
            x, y, vw, vh,
            cfg.resolution.width, cfg.resolution.height,
            cfg.widthMargin, cfg.heightMargin,
        )
        AaSessionProbe.active?.sendTouch(pt[0], pt[1], action, 0)
    }

    private fun sendDirectMultiTouch(ids: IntArray, actions: IntArray, xs: FloatArray, ys: FloatArray) {
        val cfg = directAaConfig ?: return
        val (vw, vh) = carEncoderSize
        if (vw <= 0 || vh <= 0 || ids.isEmpty()) return
        val probe = AaSessionProbe.active ?: return
        val n = minOf(ids.size, actions.size, xs.size, ys.size)
        synchronized(directPointers) {
            for (i in 0 until n) {
                val id = ids[i]
                val act = actions[i]
                val pt = NativeBridge.mapAaTouch(
                    xs[i], ys[i], vw, vh,
                    cfg.resolution.width, cfg.resolution.height,
                    cfg.widthMargin, cfg.heightMargin,
                )
                val mapped = pt[0] to pt[1]
                when (act) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        val wasEmpty = directPointers.isEmpty()
                        directPointers[id] = mapped
                        val idx = directPointers.keys.indexOf(id).coerceAtLeast(0)
                        val list = directPointers.entries.map { Triple(it.value.first, it.value.second, it.key) }
                        probe.sendTouch(list, idx, if (wasEmpty) 0 else 0)
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        directPointers.putIfAbsent(id, mapped)
                        val idx = directPointers.keys.indexOf(id).coerceAtLeast(0)
                        val list = directPointers.entries.map { Triple(it.value.first, it.value.second, it.key) }
                        probe.sendTouch(list, idx, 1)
                        directPointers.remove(id)
                    }
                    else -> {
                        directPointers[id] = mapped
                        if (i == n - 1) {
                            val list = directPointers.entries.map { Triple(it.value.first, it.value.second, it.key) }
                            probe.sendTouch(list, 0, 2)
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "CarSession"
        const val QD_MANUFACTURER = "Neusoft"
        private const val AA_WATCHDOG_CHECK_MS = 5_000L
        private const val AA_WATCHDOG_STALL_MS = 10_000L
        private const val AA_WATCHDOG_STARTUP_MS = 25_000L
        private const val AA_WATCHDOG_STALL_MAX_MS = 60_000L
        private const val MAX_SERVER_SELF_HEALS = 2
        private const val SERVER_POLL_MS = 2_000L
        private const val NOT_RESPONDING_RETRY_MS = 5_000L

        internal fun mayAutoOpenAa(released: Boolean, screen: CarScreen): Boolean =
            NativeBridge.mayAutoOpenAa(released, screen.ordinal)

        internal fun aaStalled(silentMs: Long, videoStaleMs: Long, silentLimitMs: Long): Boolean =
            NativeBridge.aaStalled(silentMs, videoStaleMs, silentLimitMs)

        internal fun lostServer(connectionActive: Boolean, inactiveForMs: Long): Boolean =
            NativeBridge.lostServer(connectionActive, inactiveForMs)

        internal fun isListening(port: Int): Boolean =
            NativeBridge.isPortListening(port)
    }
}
