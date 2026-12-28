package dev.caraalink.aa

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import dev.caraalink.settings.AppSettings
import java.nio.ByteBuffer

/**
 * Plays the AA media-sink audio channel's AAC-LC stream out the phone's own
 * speaker (or whatever `AudioManager` currently routes to -- same device
 * Android would pick for any other app's audio). Without this the channel
 * negotiates and streams fine but nothing is ever done with the bytes, which
 * is why AA audio was silent regardless of Bluetooth routing: playback was
 * simply never implemented, not a routing bug.
 *
 * AAC-LC needs its AudioSpecificConfig (the codec-config bytes, 2 bytes for
 * the plain LC case) as `csd-0` before the first real frame -- standard
 * MediaCodec usage, not part of the AA protocol itself.
 */
class AaAudioPlayer(
    private val context: Context,
    private val sampleRate: Int,
    private val channelCount: Int,
    /** True only for the on-phone Car Preview session -- see AaServiceDiscovery.configFromSettings(). */
    private val preview: Boolean = false,
) {

    companion object {
        private const val TAG = "AaAudioPlayer"

        @Volatile
        var lastUnderruns: Long = 0L
            private set

        fun resetUnderruns() {
            lastUnderruns = 0L
        }
    }

    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private var trackStarted = false
    private var pcmMode = false
    private val bufferInfo = MediaCodec.BufferInfo()
    private var lastCsd0: ByteArray? = null
    private val logger = dev.caraalink.diagnostics.DiagnosticLogger(context, "aa-audio")

    private fun buildAudioTrack(): AudioTrack {
        val channelMask = if (channelCount >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val trackBuilder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf.coerceAtLeast(4096) * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        val t = trackBuilder.build()
        if (preview) {
            val am = context.getSystemService(AudioManager::class.java)
            val speaker = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) {
                runCatching { t.preferredDevice = speaker }
                logger.log("AA audio (preview) -> built-in speaker (forced)")
            } else {
                logger.log("AA audio (preview) -> default routing (no built-in speaker device found)")
            }
        } else {
            val am = context.getSystemService(AudioManager::class.java)
            val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val routePref = AppSettings.aaAudioRoute(context)
            val usbOrAux = if (routePref == AppSettings.AaAudioRoute.LOSSLESS_PCM) {
                devices?.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_AUX_LINE ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
            } else null
            val a2dp = if (routePref == AppSettings.AaAudioRoute.BT_PREFERRED ||
                routePref == AppSettings.AaAudioRoute.LOSSLESS_PCM
            ) {
                devices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            } else null
            when {
                usbOrAux != null -> {
                    runCatching { t.preferredDevice = usbOrAux }
                    logger.log("AA lossless audio -> USB/AUX (${usbOrAux.productName})")
                }
                a2dp != null -> {
                    runCatching { t.preferredDevice = a2dp }
                    logger.log("AA audio -> Bluetooth A2DP (${a2dp.productName})")
                }
                else -> {
                    val speaker = devices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        runCatching { t.preferredDevice = speaker }
                        logger.log("AA audio -> built-in speaker (no A2DP/USB device found/wanted)")
                    } else {
                        logger.log("AA audio -> default routing (no built-in speaker device found)")
                    }
                }
            }
        }
        runCatching {
            val am = context.getSystemService(AudioManager::class.java)
            val vol = am?.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            logger.log("AA audio: STREAM_MUSIC volume = $vol/$max")
        }
        return t
    }

    /** Initializes direct lossless PCM playback (used when BetterAuto streams uncompressed 48 kHz PCM). */
    @Synchronized
    fun startPcmIfNeeded() {
        if (pcmMode && track != null) return
        stop()
        pcmMode = true
        track = buildAudioTrack()
        trackStarted = false
        logger.log("AA audio: direct PCM mode (${sampleRate}Hz ${channelCount}ch)")
    }

    @Synchronized
    fun setCodecConfig(csd0: ByteArray) {
        if (!pcmMode && codec != null && track != null && csd0.contentEquals(lastCsd0)) return
        lastCsd0 = csd0
        stop()
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
        }
        val c = runCatching {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, 0)
                start()
            }
        }.onFailure {
            Log.w(TAG, "decoder init failed", it)
            logger.log("AAC decoder init failed: $it")
        }.getOrNull() ?: return

        pcmMode = false
        codec = c
        track = buildAudioTrack()
        trackStarted = false
    }

    @Synchronized
    fun feed(frame: ByteArray) {
        if (pcmMode || codec == null) {
            if (track == null) startPcmIfNeeded()
            val t = track ?: return
            if (frame.isEmpty()) return
            if (!trackStarted) {
                t.play()
                trackStarted = true
            }
            t.write(frame, 0, frame.size)
            lastUnderruns = runCatching { t.underrunCount.toLong() }.getOrDefault(lastUnderruns)
            return
        }
        val c = codec ?: return
        val t = track ?: return
        try {
            val inIndex = c.dequeueInputBuffer(10_000)
            if (inIndex >= 0) {
                val buffer = c.getInputBuffer(inIndex) ?: return
                buffer.clear()
                buffer.put(frame)
                c.queueInputBuffer(inIndex, 0, frame.size, 0, 0)
            }
            var outIndex = c.dequeueOutputBuffer(bufferInfo, 0)
            while (outIndex >= 0) {
                val out = c.getOutputBuffer(outIndex)
                if (out != null && bufferInfo.size > 0) {
                    val pcm = ByteArray(bufferInfo.size)
                    out.get(pcm)
                    if (!trackStarted) {
                        t.play()
                        trackStarted = true
                    }
                    t.write(pcm, 0, pcm.size)
                }
                c.releaseOutputBuffer(outIndex, false)
                outIndex = c.dequeueOutputBuffer(bufferInfo, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "feed failed", e)
        }
    }

    @Synchronized
    fun stop() {
        pcmMode = false
        trackStarted = false
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        track?.let { runCatching { it.stop() }; runCatching { it.release() } }
        track = null
    }
}
