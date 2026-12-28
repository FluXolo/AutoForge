package dev.caraalink.aa

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Minimal H.264 Annex-B decoder for the AA video channel's raw NAL bytes,
 * rendering straight to a [Surface]. Standard [MediaCodec] usage (not part
 * of any reverse-engineered protocol) -- each [feed] call is one AA
 * `MEDIA_MESSAGE_DATA` frame's payload after the 8-byte timestamp is
 * stripped (see [AaSessionProbe.videoSink]). A frame containing inline
 * SPS/PPS + IDR NALs (AA's first frame) initializes the decoder without
 * needing CSD buffers, same as any Annex-B keyframe.
 */
class AaVideoDecoder(
    private val width: Int,
    private val height: Int,
    private val onFrameDropped: (() -> Unit)? = null,
    private val onFatalError: (() -> Unit)? = null,
) {

    private var codec: MediaCodec? = null
    private var thread: HandlerThread? = null
    private var freeInputs = LinkedBlockingQueue<Int>()
    @Volatile private var waitingForKeyFrame = false

    @Synchronized
    fun start(surface: Surface) {
        stop()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        ) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val inputs = LinkedBlockingQueue<Int>()
        val t = HandlerThread("AaVideoDecoder", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        // Async mode shows each frame as soon as it's decoded, instead of when the next frame is fed in.
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                inputs.offer(index)
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                runCatching { codec.releaseOutputBuffer(index, true) }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.w(TAG, "decoder error (recoverable=${e.isRecoverable} transient=${e.isTransient})", e)
                if (!e.isTransient) {
                    onFatalError?.invoke()
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        }, Handler(t.looper))
        c.configure(format, surface, null, 0)
        c.start()
        codec = c
        thread = t
        freeInputs = inputs
        waitingForKeyFrame = false
    }

    @Synchronized
    fun feed(timestampUs: Long, nal: ByteArray) {
        val c = codec ?: return
        dev.caraalink.diagnostics.PerfStats.recordAaFrame(nal.size)
        if (waitingForKeyFrame) {
            if (!containsKeyFrameOrConfig(nal)) {
                return
            }
            waitingForKeyFrame = false
        }
        try {
            val index = freeInputs.poll(50, TimeUnit.MILLISECONDS) ?: run {
                waitingForKeyFrame = true
                dev.caraalink.diagnostics.PerfStats.incAaDecoderMisses()
                onFrameDropped?.invoke()
                return
            }
            val buffer = c.getInputBuffer(index) ?: return
            buffer.clear()
            if (nal.size > buffer.remaining()) {
                Log.w(TAG, "dropping oversized NAL (${nal.size}B > ${buffer.remaining()}B) and requesting keyframe")
                waitingForKeyFrame = true
                c.queueInputBuffer(index, 0, 0, 0, 0)
                dev.caraalink.diagnostics.PerfStats.incAaDecoderMisses()
                onFrameDropped?.invoke()
                return
            }
            buffer.put(nal)
            c.queueInputBuffer(index, 0, nal.size, timestampUs, 0)
        } catch (e: Exception) {
            Log.w(TAG, "feed failed", e)
        }
    }

    private fun containsKeyFrameOrConfig(data: ByteArray): Boolean {
        var i = 0
        while (i + 3 < data.size) {
            val hdrIdx = when {
                i + 4 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> i + 4
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> i + 3
                else -> {
                    i++
                    continue
                }
            }
            val nalType = data[hdrIdx].toInt() and 0x1F
            if (nalType == 5 || nalType == 7 || nalType == 8) return true
            i = hdrIdx + 1
        }
        return false
    }

    @Synchronized
    fun stop() {
        codec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        codec = null
        thread?.quitSafely()
        thread = null
    }

    private companion object {
        const val TAG = "AaVideoDecoder"
    }
}
