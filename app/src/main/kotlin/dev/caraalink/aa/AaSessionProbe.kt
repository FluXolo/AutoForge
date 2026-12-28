package dev.caraalink.aa

import android.content.Context
import android.util.Log
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.AaSessionCallback
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin Kotlin wrapper over Rust `aa-proto::AaSession` (`NativeBridge.aaSession*`).
 * Owns Android MediaCodec/AudioTrack/AudioRecord callbacks and delegates all TLSv1.2,
 * protobuf framing, control/media/audio channels, and reconnect state to Rust.
 */
class AaSessionProbe(
    private val context: Context,
    private val config: Config = Config(),
) {

    data class Config(
        val host: String = "127.0.0.1",
        val port: Int = 5277,
        val connectTimeoutMs: Int = 5_000,
        val readTimeoutMs: Int = 15_000,
        val handshakeTimeoutMs: Int = 0,
        val maxMessages: Int = 2_000,
        val versionMajor: Int? = null,
        val versionMinor: Int? = null,
        val maxAttempts: Int = 8,
        val retryDelayMs: Long = 2_000,
        val preview: Boolean = false,
        val relayPin: String? = null,
    )

    companion object {
        private const val TAG = "AaSessionProbe"

        @Volatile
        var active: AaSessionProbe? = null
            private set
    }

    private val logger = DiagnosticLogger(context, "aa-session")
    private val running = AtomicBoolean(false)

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    var onEstablished: (() -> Unit)? = null

    @Volatile
    var onGaveUp: (() -> Unit)? = null

    @Volatile
    var onServerUnresponsive: (() -> Unit)? = null

    @Volatile
    var videoSink: ((timestampUs: Long, nal: ByteArray) -> Unit)? = null

    @Volatile
    private var audioPlayer: AaAudioPlayer? = null

    @Volatile
    private var micCapture: AaMicCapture? = null

    val lastVideoFrameAt: Long
        get() = nativeHandle.takeIf { it != 0L }?.let { NativeBridge.aaSessionLastVideoFrameAtMs(it) } ?: 0L

    val lastMessageAt: Long
        get() = nativeHandle.takeIf { it != 0L }?.let { NativeBridge.aaSessionLastMessageAtMs(it) } ?: 0L

    val isConnectionActive: Boolean
        get() = nativeHandle.takeIf { it != 0L }?.let { NativeBridge.aaSessionIsConnectionActive(it) } ?: false

    val hasReceivedVideo: Boolean
        get() = nativeHandle.takeIf { it != 0L }?.let { NativeBridge.aaSessionHasReceivedVideo(it) } ?: false

    fun attachVideoSink(sink: (timestampUs: Long, nal: ByteArray) -> Unit) {
        videoSink = sink
        val h = nativeHandle
        if (h != 0L) {
            NativeBridge.aaSessionReplayCachedVideo(h)
        }
    }

    fun sendTouch(pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) {
        val h = nativeHandle
        if (h == 0L || pointers.isEmpty()) return
        val xs = IntArray(pointers.size) { pointers[it].first }
        val ys = IntArray(pointers.size) { pointers[it].second }
        val ids = IntArray(pointers.size) { pointers[it].third }
        NativeBridge.aaSessionSendTouch(h, xs, ys, ids, actionIndex, action)
    }

    fun sendTouch(x: Int, y: Int, action: Int, pointerId: Int = 0) {
        sendTouch(listOf(Triple(x, y, pointerId)), 0, action)
    }

    fun ping() {
        val h = nativeHandle
        if (h != 0L) NativeBridge.aaSessionPing(h)
    }

    fun sendKey(keycode: Int) {
        val h = nativeHandle
        if (h != 0L) NativeBridge.aaSessionSendKey(h, keycode)
    }

    fun pushNightMode(isNight: Boolean) {
        val h = nativeHandle
        if (h != 0L) NativeBridge.aaSessionPushNightMode(h, isNight)
    }

    fun requestKeyFrame() {
        val h = nativeHandle
        if (h != 0L) NativeBridge.aaSessionRequestKeyFrame(h)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "start: already running")
            return
        }
        val certPem = runCatching { context.assets.open("aa/headunit.crt").use { it.readBytes() } }
            .getOrElse {
                Log.e(TAG, "failed to read aa/headunit.crt", it)
                running.set(false)
                onGaveUp?.invoke()
                return
            }
        val keyPem = runCatching { context.assets.open("aa/headunit.key").use { it.readBytes() } }
            .getOrElse {
                Log.e(TAG, "failed to read aa/headunit.key", it)
                running.set(false)
                onGaveUp?.invoke()
                return
            }

        val cfgJson = JSONObject().apply {
            put("host", config.host)
            put("port", config.port)
            put("connectTimeoutMs", config.connectTimeoutMs)
            put("readTimeoutMs", config.readTimeoutMs)
            put("handshakeTimeoutMs", config.handshakeTimeoutMs)
            put("maxMessages", config.maxMessages)
            put("versionMajor", config.versionMajor ?: JSONObject.NULL)
            put("versionMinor", config.versionMinor ?: JSONObject.NULL)
            put("maxAttempts", config.maxAttempts)
            put("retryDelayMs", config.retryDelayMs)
            put("preview", config.preview)
            if (!config.relayPin.isNullOrBlank()) {
                put("relayPin", config.relayPin)
            }
        }.toString()

        val handle = NativeBridge.aaSessionCreate(
            cfgJson,
            certPem,
            keyPem,
            object : AaSessionCallback {
                override fun onLog(line: String) = logger.log(line)

                override fun onLogBytes(direction: String, bytes: ByteArray) =
                    logger.logBytes(direction, bytes, bytes.size)

                override fun isVerboseLogging(): Boolean = AppSettings.verboseLogging(context)

                override fun getNightMode(): Int = when (NightMode.current(context)) {
                    false -> 0
                    true -> 1
                    null -> -1
                }

                override fun isBypassDrivingLock(): Boolean = AppSettings.bypassDrivingLock(context)

                override fun resolveDiscoveryConfigJson(): String =
                    AaServiceDiscovery.resolveConfigJson(context, preview = config.preview)

                override fun onEstablished() {
                    onEstablished?.invoke()
                }

                override fun onGaveUp() {
                    if (active === this@AaSessionProbe) active = null
                    running.set(false)
                    cleanupMedia()
                    onGaveUp?.invoke()
                }

                override fun onServerUnresponsive() {
                    if (active === this@AaSessionProbe) active = null
                    running.set(false)
                    cleanupMedia()
                    onServerUnresponsive?.invoke()
                }

                override fun onVideoFrame(timestampUs: Long, nal: ByteArray) {
                    videoSink?.invoke(timestampUs, nal)
                }

                override fun onAudioCodecConfig(csd0: ByteArray) {
                    val player = audioPlayer ?: AaAudioPlayer(context, 48_000, 2, config.preview).also {
                        audioPlayer = it
                    }
                    player.setCodecConfig(csd0)
                }

                override fun onAudioFrame(frame: ByteArray) {
                    val player = audioPlayer ?: AaAudioPlayer(context, 48_000, 2, config.preview).also {
                        it.startPcmIfNeeded()
                        audioPlayer = it
                    }
                    player.feed(frame)
                }

                override fun onAudioStop() {
                    audioPlayer?.stop()
                    audioPlayer = null
                }

                override fun onMicStart() {
                    val h = nativeHandle
                    if (h == 0L) return
                    if (micCapture == null) {
                        micCapture = AaMicCapture(context) { pcm ->
                            val activeHandle = nativeHandle
                            if (activeHandle != 0L) {
                                NativeBridge.aaSessionSendMicPcm(activeHandle, pcm)
                            }
                        }
                    }
                    micCapture?.start()
                }

                override fun onMicStop() {
                    micCapture?.stop()
                    micCapture = null
                }
            },
        )

        if (handle == 0L) {
            Log.e(TAG, "aaSessionCreate failed")
            running.set(false)
            onGaveUp?.invoke()
            return
        }

        nativeHandle = handle
        active = this
        NativeBridge.aaSessionStart(handle)
    }

    fun stop() {
        val h = nativeHandle
        nativeHandle = 0L
        if (active === this) active = null
        if (!running.compareAndSet(true, false) && h == 0L) return
        cleanupMedia()
        if (h != 0L) {
            NativeBridge.aaSessionDestroy(h)
        }
    }

    private fun cleanupMedia() {
        audioPlayer?.stop()
        audioPlayer = null
        micCapture?.stop()
        micCapture = null
    }
}
