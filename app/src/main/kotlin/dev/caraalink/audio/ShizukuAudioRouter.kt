package dev.caraalink.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Shizuku Lossless Car Audio Router (48 kHz 16-bit Stereo PCM, 1,536 kbps uncompressed).
 *
 * Inspired by BetterAuto's `AudioRouterService`, but running via our shell-free `app_process`
 * worker ([ShizukuAudioRouterWorker]) with authenticated loopback streaming and automatic
 * stdin-EOF `AudioPolicy` teardown so phone audio is NEVER stranded on crash.
 *
 * Captures all phone media apps (even apps that opt out of `AudioPlaybackCapture`) at fixed
 * full-scale volume and plays them directly to the pinned car audio endpoint (USB Audio / AUX /
 * Bluetooth A2DP) via a `PERFORMANCE_MODE_LOW_LATENCY` `AudioTrack` without phone volume
 * attenuation or unexpected speaker bleed.
 */
object ShizukuAudioRouter {

    enum class OutputTarget { AUTO_CAR, USB_OR_AUX, BLUETOOTH_A2DP, SYSTEM_DEFAULT }

    data class AudioRouterState(
        val active: Boolean = false,
        val statusText: String = "Off",
        val outputDeviceName: String = "",
        val sampleRateHz: Int = 48_000,
        val channels: Int = 2,
        val levelRms: Float = 0f,
        val underruns: Long = 0L,
        val lastError: String? = null,
    )

    private const val APP_PROCESS_BIN = "/system/bin/app_process"
    private const val SAMPLE_RATE = 48_000
    private const val CHANNELS = 2

    private val running = AtomicBoolean(false)
    private val _state = MutableStateFlow(AudioRouterState())
    val state: StateFlow<AudioRouterState> = _state

    @Volatile private var workerProcess: ShizukuRemoteProcess? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var pumpThread: Thread? = null

    fun isActive(): Boolean = running.get()

    fun underrunCount(): Long = _state.value.underruns

    /** Starts lossless Shizuku audio routing in the background if enabled and Shizuku is ready. */
    fun startIfEnabled(context: Context) {
        if (!AppSettings.shizukuAudioRouter(context)) return
        start(context)
    }

    @Synchronized
    fun start(context: Context): Boolean {
        if (running.get()) return true
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "audio-router")
        if (!HeadUnitAutoStart.isShizukuReady()) {
            _state.value = AudioRouterState(
                active = false,
                statusText = "Shizuku required",
                lastError = "Shizuku is not running or permission not granted",
            )
            log.log("cannot start: Shizuku not ready")
            return false
        }
        if (!running.compareAndSet(false, true)) return true

        val t = Thread({
            runRouterLoop(app, log)
        }, "AF-AudioRouter").apply { isDaemon = true }
        pumpThread = t
        t.start()
        return true
    }

    @Synchronized
    fun stop() {
        running.set(false)
        workerProcess?.let { proc ->
            runCatching { proc.outputStream.write("STOP\n".toByteArray(Charsets.US_ASCII)) }
            runCatching { proc.outputStream.flush() }
            runCatching { proc.outputStream.close() }
            runCatching { proc.destroy() }
        }
        workerProcess = null
        clientSocket?.let { runCatching { it.close() } }
        clientSocket = null
        serverSocket?.let { runCatching { it.close() } }
        serverSocket = null
        audioTrack?.let { tr ->
            runCatching { tr.stop() }
            runCatching { tr.release() }
        }
        audioTrack = null
        pumpThread?.interrupt()
        pumpThread = null
        _state.value = AudioRouterState(active = false, statusText = "Off")
    }

    private fun runRouterLoop(app: Context, log: DiagnosticLogger) {
        val tokenBytes = ByteArray(32)
        SecureRandom().nextBytes(tokenBytes)
        val token = tokenBytes.joinToString("") { "%02x".format(it) }

        var srv: ServerSocket? = null
        var cli: Socket? = null
        var proc: ShizukuRemoteProcess? = null
        var track: AudioTrack? = null
        try {
            srv = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
            srv.soTimeout = 6_000
            serverSocket = srv
            val port = srv.localPort

            val apkPath = app.applicationInfo.sourceDir
            val cmd = arrayOf(
                APP_PROCESS_BIN,
                "-Djava.class.path=$apkPath",
                "/system/bin",
                "--nice-name=autoforge:audio",
                ShizukuAudioRouterWorker::class.java.name,
            )
            // env = null preserves system BOOTCLASSPATH & ANDROID_ROOT.
            val newProcMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            proc = newProcMethod.invoke(null, cmd, null, null) as ShizukuRemoteProcess
            workerProcess = proc

            val cfgJson = JSONObject().apply {
                put("port", port)
                put("token", token)
                put("excludeUid", Process.myUid())
                put("sampleRate", SAMPLE_RATE)
                put("channels", CHANNELS)
                put("includeNav", AppSettings.shizukuAudioIncludeNav(app))
            }.toString() + "\n"
            proc.outputStream.write(cfgJson.toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()

            // Drain BOTH stdout and stderr asynchronously so pipe buffers never stall app_process.
            val pRef = proc
            Thread({
                runCatching {
                    BufferedReader(InputStreamReader(pRef.inputStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            log.log("worker: $line")
                            if (line.startsWith("ERR:")) {
                                _state.value = _state.value.copy(lastError = line.removePrefix("ERR:"))
                            }
                            line = br.readLine()
                        }
                    }
                }
            }, "AF-AudioRouter-out").apply { isDaemon = true; start() }
            Thread({
                runCatching {
                    BufferedReader(InputStreamReader(pRef.errorStream)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            log.log("worker-err: $line")
                            line = br.readLine()
                        }
                    }
                }
            }, "AF-AudioRouter-err").apply { isDaemon = true; start() }

            cli = srv.accept()
            cli.tcpNoDelay = true
            cli.soTimeout = 5_000
            clientSocket = cli
            val input = cli.getInputStream()

            // Verify 64-byte hex auth line before accepting audio frames.
            val authBuf = ByteArray(65)
            var got = 0
            while (got < authBuf.size) {
                val n = input.read(authBuf, got, authBuf.size - got)
                if (n <= 0) error("worker closed before auth")
                got += n
            }
            val receivedToken = String(authBuf, 0, 64, Charsets.US_ASCII)
            if (receivedToken != token || authBuf[64] != '\n'.code.toByte()) {
                error("loopback auth mismatch")
            }

            val (builtTrack, deviceLabel) = buildPinnedAudioTrack(app, log)
            track = builtTrack
            audioTrack = builtTrack
            builtTrack.play()

            _state.value = AudioRouterState(
                active = true,
                statusText = "Lossless 48 kHz PCM -> $deviceLabel",
                outputDeviceName = deviceLabel,
                sampleRateHz = SAMPLE_RATE,
                channels = CHANNELS,
            )
            log.log("Lossless Shizuku Audio Router active -> $deviceLabel (48kHz 16-bit stereo PCM)")

            val pcm = ByteArray(3840) // 20 ms at 48 kHz stereo 16-bit
            var frameTick = 0L
            while (running.get()) {
                val n = input.read(pcm, 0, pcm.size)
                if (n < 0) break
                if (n == 0) continue
                builtTrack.write(pcm, 0, n)
                frameTick++
                if (frameTick % 10L == 0L) {
                    val rms = computeRms16(pcm, n)
                    val underruns = runCatching { builtTrack.underrunCount.toLong() }.getOrDefault(0L)
                    _state.value = _state.value.copy(
                        active = true,
                        levelRms = rms,
                        underruns = underruns,
                    )
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                val msg = t.message ?: t.javaClass.simpleName
                log.log("audio router stopped with error: $msg")
                _state.value = AudioRouterState(
                    active = false,
                    statusText = "Fallback (standard audio)",
                    lastError = msg,
                )
            }
        } finally {
            running.set(false)
            runCatching { track?.stop() }
            runCatching { track?.release() }
            runCatching { cli?.close() }
            runCatching { srv?.close() }
            runCatching { proc?.outputStream?.close() }
            runCatching { proc?.destroy() }
            if (audioTrack === track) audioTrack = null
            if (clientSocket === cli) clientSocket = null
            if (serverSocket === srv) serverSocket = null
            if (workerProcess === proc) workerProcess = null
            if (_state.value.active) {
                _state.value = AudioRouterState(active = false, statusText = "Off")
            }
        }
    }

    private fun buildPinnedAudioTrack(app: Context, log: DiagnosticLogger): Pair<AudioTrack, String> {
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf.coerceAtLeast(3840) * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        val track = builder.build()

        val target = AppSettings.shizukuAudioOutputTarget(app)
        val am = app.getSystemService(AudioManager::class.java)
        val outputs = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()

        val usbOrAux = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_AUX_LINE ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
        }
        val a2dp = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }

        val chosen: AudioDeviceInfo? = when (target) {
            OutputTarget.USB_OR_AUX -> usbOrAux
            OutputTarget.BLUETOOTH_A2DP -> a2dp
            OutputTarget.AUTO_CAR -> usbOrAux ?: a2dp
            OutputTarget.SYSTEM_DEFAULT -> null
        }

        val label = if (chosen != null) {
            val ok = runCatching { track.preferredDevice = chosen }.getOrDefault(false)
            val prod = chosen.productName?.toString()?.takeIf { it.isNotBlank() } ?: deviceTypeLabel(chosen.type)
            log.log("pinned AudioTrack to $prod (type=${chosen.type}, ok=$ok)")
            prod
        } else {
            log.log("using system default AudioTrack routing (target=$target)")
            "Car / System Audio"
        }
        return track to label
    }

    private fun deviceTypeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Audio"
        AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "AUX / Wired"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Car Bluetooth"
        else -> "Audio Out"
    }

    internal fun computeRms16(pcm: ByteArray, length: Int): Float {
        val samples = length / 2
        if (samples <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        return sqrt(sumSq / samples).toFloat().coerceIn(0f, 1f)
    }
}
