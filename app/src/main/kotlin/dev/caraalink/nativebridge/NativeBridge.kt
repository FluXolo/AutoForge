package dev.caraalink.nativebridge

interface AaSessionCallback {
    fun onLog(line: String)
    fun onLogBytes(direction: String, bytes: ByteArray)
    fun isVerboseLogging(): Boolean
    fun getNightMode(): Int
    fun isBypassDrivingLock(): Boolean
    fun resolveDiscoveryConfigJson(): String
    fun onEstablished()
    fun onGaveUp()
    fun onServerUnresponsive()
    fun onVideoFrame(timestampUs: Long, nal: ByteArray)
    fun onAudioCodecConfig(csd0: ByteArray)
    fun onAudioFrame(frame: ByteArray)
    fun onAudioStop()
    fun onMicStart()
    fun onMicStop()
}

interface CarSessionCallback {
    fun onLog(line: String)
    fun onLogBytes(dir: String, bytes: ByteArray)
    fun isVerboseLogging(): Boolean
    fun getVideoBitrateKbps(): Int
    fun getVideoFpsPreference(): Int
    fun isAdaptiveBitrateEnabled(): Boolean
    fun queryGpsJson(): ByteArray
    fun checkNetworkJson(): ByteArray
    fun onClientInfo(carBrand: String?, carModel: String?, carId: String?)
    fun onConfigureEncoder(width: Int, height: Int, fps: Int, bitRate: Int)
    fun onUpdateBitrate(bitRateBps: Int)
    fun onRequestKeyFrame()
    fun onDisplayTouch(action: Int, x: Float, y: Float)
    fun onDisplayMultiTouch(ids: IntArray, actions: IntArray, xs: FloatArray, ys: FloatArray)
    fun onDisplayRedraw()
    fun onCarKey(androidKeyCode: Int)
    fun onCloseAa()
    fun onStreaming()
    fun onTransportClosed(reason: String)
    fun onMirrorFrameStats(size: Int)
    fun onMirrorFrameDropped(count: Long)
}

interface UsbIoBridge {
    fun read(maxLen: Int): ByteArray?
    fun write(data: ByteArray): Boolean
    fun close()
}

interface RelayHostCallback {
    fun onLog(line: String)
    fun isAaServerRunning(): Boolean
    fun onNeedsAaServer()
    fun onClientConnected(peer: String)
    fun onClientDisconnected(peer: String)
    fun onBadPin(peer: String)
}

interface ReverseBridgeCallback {
    fun onLog(line: String)
    fun onMainPhoneConnected(peer: String, localAaPort: Int)
    fun onMainPhoneDisconnected(peer: String)
    fun onBadPin(peer: String)
}

interface WirelessAaAcceptorCallback {
    fun onLog(line: String)
    fun onPhoneConnected(peer: String, localAaPort: Int)
    fun onPhoneDisconnected(peer: String)
}

object NativeBridge {
    init {
        System.loadLibrary("aabridge")
    }

    // ---- Init & Diagnostics ----
    @JvmStatic external fun initLogging()
    @JvmStatic external fun hexPreview(data: ByteArray, max: Int): String
    @JvmStatic external fun diagLog(logsDir: String, tag: String, line: String)
    @JvmStatic external fun diagLogBytes(logsDir: String, tag: String, dir: String, data: ByteArray, len: Int)
    @JvmStatic external fun diagLatestLogFile(logsDir: String): String?
    @JvmStatic external fun diagZipAllLogs(logsDir: String, reportsDir: String): String?
    @JvmStatic external fun diagClearAll(logsDir: String)
    @JvmStatic external fun perfRecordMirrorFrame(size: Int)
    @JvmStatic external fun perfRecordAaFrame(size: Int)
    @JvmStatic external fun perfAddMirrorDropped(delta: Long)
    @JvmStatic external fun perfIncAaReconnects()
    @JvmStatic external fun perfIncAaDecoderMisses()
    @JvmStatic external fun perfSummary(): String
    @JvmStatic external fun perfReset()
    @JvmStatic external fun evaluateDriveHealthJson(inputJson: String): String?
    @JvmStatic external fun formatDriveHealthShareText(reportJson: String): String?

    // ---- Policies, Math, Discovery, Settings, Support, Updates, Nearby, CarHello ----
    @JvmStatic external fun homeState(serverRunning: Boolean, carConnected: Boolean, wirelessPhaseOrdinal: Int): Int
    @JvmStatic external fun shouldAutoConnect(
        phaseOrdinal: Int,
        carLinkOrdinal: Int,
        wirelessPhaseOrdinal: Int,
        hasRememberedCar: Boolean,
    ): Boolean
    @JvmStatic external fun isRepeatedAttach(redelivered: Boolean, phaseOrdinal: Int, carLinkOrdinal: Int): Boolean
    @JvmStatic external fun shouldAutoOpenAaServer(carScreenOrdinal: Int, serverRunning: Boolean): Boolean
    @JvmStatic external fun shouldStopOnError(
        previousPhaseOrdinal: Int,
        phaseOrdinal: Int,
        carLinkOrdinal: Int,
        wirelessPhaseOrdinal: Int,
    ): Boolean
    @JvmStatic external fun afterFailedAttempt(reconnectUntil: Long, nowMs: Long): Int
    @JvmStatic external fun isTransportIoFailure(reason: String): Boolean
    @JvmStatic external fun qdReconnectDelayMs(attempt: Int): Long
    @JvmStatic external fun qdAbsentAccessoryShouldStop(consecutiveAbsent: Int): Boolean
    @JvmStatic external fun carbitReconnectDelayMs(attempt: Int): Long
    @JvmStatic external fun videoDpiAuto(width: Int, height: Int): Int
    @JvmStatic external fun isNightMode(lat: Double, lon: Double, epochMillis: Long): Boolean
    @JvmStatic external fun solarAltitudeDeg(lat: Double, lon: Double, epochMillis: Long): Double
    @JvmStatic external fun evaluateAutoBrightnessJson(
        hasLatLon: Boolean,
        lat: Double,
        lon: Double,
        epochMillis: Long,
        localHour: Int,
        hasLux: Boolean,
        ambientLux: Float,
        luxThreshold: Float,
        carNightState: Int,
        previousNight: Boolean,
        curveEnabled: Boolean,
    ): String
    @JvmStatic external fun obdParseMode01Json(pidCmd: String, raw: String): String?
    @JvmStatic external fun obdParseAtrvVolts(raw: String): Double
    @JvmStatic external fun obdParseDtcsJson(raw: String, pending: Boolean): String
    @JvmStatic external fun obdIsClearAck(raw: String): Boolean
    @JvmStatic external fun obdComputeBoostKpa(mapKpa: Double, baroKpa: Double): Double
    @JvmStatic external fun inspectHeadUnitUiJson(xml: String, guessByPosition: Boolean): String
    @JvmStatic external fun isAllowedUpdateUrl(url: String): Boolean
    @JvmStatic external fun isUpdateAvailable(latestVersion: String, currentVersion: String): Boolean
    @JvmStatic external fun parseLatestReleaseJson(json: String, currentVersion: String): String?
    @JvmStatic external fun computeAaDisplayLayout(
        areaW: Int,
        areaH: Int,
        videoW: Int,
        videoH: Int,
        widthMargin: Int,
        heightMargin: Int,
        fillMode: Boolean,
    ): String
    @JvmStatic external fun mapAaTouch(
        rawX: Float,
        rawY: Float,
        viewW: Int,
        viewH: Int,
        videoW: Int,
        videoH: Int,
        widthMargin: Int,
        heightMargin: Int,
    ): IntArray
    @JvmStatic external fun resolveAaDiscoveryConfigJson(inputJson: String): String
    @JvmStatic external fun describeAaDiscoveryConfigJson(configJson: String): String
    @JvmStatic external fun carHelloSend(host: String, localIp: String?, packageName: String?, port: Int): Boolean
    @JvmStatic external fun findCarJson(peersJson: String, rememberedJson: String): String?
    @JvmStatic external fun isCarType(primaryType: String?): Boolean
    @JvmStatic external fun listOrderJson(peersJson: String, rememberedJson: String?): String
    @JvmStatic external fun acceptsInterface(name: String?): Boolean
    @JvmStatic external fun isPortListening(port: Int): Boolean
    @JvmStatic external fun mayAutoOpenAa(released: Boolean, carScreenOrdinal: Int): Boolean
    @JvmStatic external fun aaStalled(silentMs: Long, videoStaleMs: Long, silentLimitMs: Long): Boolean
    @JvmStatic external fun lostServer(connectionActive: Boolean, inactiveForMs: Long): Boolean
    @JvmStatic external fun carScreenUpdate(width: Int, height: Int)
    @JvmStatic external fun carScreenWidth(): Int
    @JvmStatic external fun carScreenHeight(): Int
    @JvmStatic external fun carScreenFps(): Int
    @JvmStatic external fun carScreenIsPortrait(): Int
    @JvmStatic external fun carProfilesSnapshotFromJson(mapJson: String): String?
    @JvmStatic external fun carProfilesParseSnapshot(json: String): String?
    @JvmStatic external fun socketTransportAccepted(): Int

    // ---- AA Session ----
    @JvmStatic external fun aaSessionCreate(
        configJson: String,
        certPem: ByteArray,
        keyPem: ByteArray,
        callback: AaSessionCallback,
    ): Long
    @JvmStatic external fun aaSessionStart(handle: Long)
    @JvmStatic external fun aaSessionStop(handle: Long)
    @JvmStatic external fun aaSessionDestroy(handle: Long)
    @JvmStatic external fun aaSessionPing(handle: Long)
    @JvmStatic external fun aaSessionSendTouch(
        handle: Long,
        xs: IntArray,
        ys: IntArray,
        ids: IntArray,
        actionIndex: Int,
        action: Int,
    )
    @JvmStatic external fun aaSessionSendKey(handle: Long, keycode: Int)
    @JvmStatic external fun aaSessionPushNightMode(handle: Long, isNight: Boolean)
    @JvmStatic external fun aaSessionRequestKeyFrame(handle: Long)
    @JvmStatic external fun aaSessionSendMicPcm(handle: Long, pcm: ByteArray)
    @JvmStatic external fun aaSessionReplayCachedVideo(handle: Long): Boolean
    @JvmStatic external fun aaSessionIsConnectionActive(handle: Long): Boolean
    @JvmStatic external fun aaSessionHasReceivedVideo(handle: Long): Boolean
    @JvmStatic external fun aaSessionLastVideoFrameAtMs(handle: Long): Long
    @JvmStatic external fun aaSessionLastMessageAtMs(handle: Long): Long

    // ---- Car Session ----
    @JvmStatic external fun carSessionCreate(deviceJson: String, callback: CarSessionCallback): Long
    @JvmStatic external fun carSessionStartCable(handle: Long, isQd: Boolean, fd: Int): Boolean
    @JvmStatic external fun carSessionStartCableIo(handle: Long, isQd: Boolean, usbIo: UsbIoBridge): Boolean
    @JvmStatic external fun carSessionStartWireless(handle: Long): Boolean
    @JvmStatic external fun carSessionStartWirelessQd(handle: Long): Boolean
    @JvmStatic external fun carSessionStop(handle: Long)
    @JvmStatic external fun carSessionDestroy(handle: Long)
    @JvmStatic external fun carSessionMarkEncoderReady(handle: Long, ready: Boolean)
    @JvmStatic external fun carSessionOnEncodedFrame(
        handle: Long,
        data: ByteArray,
        isConfig: Boolean,
        isKey: Boolean,
    )
    @JvmStatic external fun carSessionIsReleased(handle: Long): Boolean
    @JvmStatic external fun carSessionStatsSnapshot(handle: Long): LongArray

    // ---- Spare-Phone Relay ----
    @JvmStatic external fun relayHostStart(pin: String, deviceName: String, callback: RelayHostCallback): Long
    @JvmStatic external fun relayHostStop(handle: Long)
    @JvmStatic external fun relayHostDestroy(handle: Long)
    @JvmStatic external fun relayHostIsClientConnected(handle: Long): Boolean
    @JvmStatic external fun relayDiscoverHostJson(gatewayHint: String?, savedIp: String?, timeoutMs: Long): String?
    @JvmStatic external fun relayPinDigestHex(pin: String): String
    @JvmStatic external fun relayReverseBridgeStart(pin: String, callback: ReverseBridgeCallback): Long
    @JvmStatic external fun relayReverseBridgeLocalPort(handle: Long): Int
    @JvmStatic external fun relayReverseBridgeIsConnected(handle: Long): Boolean
    @JvmStatic external fun relayReverseBridgeDestroy(handle: Long)
    @JvmStatic external fun relayReverseClientRunFd(fd: Int, pin: String, aaPort: Int): Int
    @JvmStatic external fun relayReverseClientStop()

    // ---- Native Wireless AA RFCOMM Responder & TCP Acceptor ----
    @JvmStatic external fun waaBuildVersionRequest(is5Ghz: Boolean): ByteArray
    @JvmStatic external fun waaBuildStartRequest(ip: String, port: Int): ByteArray
    @JvmStatic external fun waaHandlePhoneFrameJson(profileJson: String, msgId: Int, payload: ByteArray): String?
    @JvmStatic external fun waaAcceptorStart(listenPort: Int, callback: WirelessAaAcceptorCallback): Long
    @JvmStatic external fun waaAcceptorListenPort(handle: Long): Int
    @JvmStatic external fun waaAcceptorLocalPort(handle: Long): Int
    @JvmStatic external fun waaAcceptorIsConnected(handle: Long): Boolean
    @JvmStatic external fun waaAcceptorDestroy(handle: Long)
}
