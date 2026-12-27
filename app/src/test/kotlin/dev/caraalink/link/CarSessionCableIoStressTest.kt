package dev.caraalink.link

import dev.caraalink.nativebridge.CarSessionCallback
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.nativebridge.RelayHostCallback
import dev.caraalink.nativebridge.UsbIoBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end JNI stress tests covering:
 * 1. Real Geely Emgrand `Neusoft/QDriveLink` (`1760x720 @ 60fps`, `BitRate: 3801600`) USB
 *    handshake + 120-frame H.264 burst + clean soft-close (`VIDEO_CTRL PlayStatus=0`) + `close()`
 *    hook through `NativeBridge.carSessionStartCableIo`.
 * 2. Rapid 10x Pocket Relay Host start/stop cycles across JNI proving zero `EADDRINUSE`.
 */
class CarSessionCableIoStressTest {

    private fun buildQd5a5aJsonFrame(msgType: Int, json: String): ByteArray {
        val payload = json.toByteArray(Charsets.UTF_8)
        val total = 16 + payload.size
        val padded = ((total + 511) / 512) * 512
        val buf = ByteBuffer.allocate(padded).order(ByteOrder.BIG_ENDIAN)
        buf.put('5'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('5'.code.toByte())
        buf.put('A'.code.toByte())
        buf.putInt(total) // bytes 4..7: total frame length (16-byte header + ext + payload)
        buf.putShort(0) // bytes 8..9: ext length = 0
        buf.put(msgType.toByte()) // byte 10: msg_type
        buf.put(0) // byte 11
        buf.put(0) // byte 12
        buf.put(1) // byte 13: FORMAT_JSON
        buf.put(0) // byte 14
        buf.put(0) // byte 15
        buf.put(payload)
        return buf.array()
    }

    @Test
    fun geelyEmgrandQdCableIoHandshakeBurstAndCleanSoftClose() {
        val rxQueue = LinkedBlockingQueue<ByteArray>()
        val txWire = ByteArrayOutputStream()
        val closedFlag = AtomicBoolean(false)
        val encoderConfigured = CountDownLatch(1)
        val streamingLatch = CountDownLatch(1)
        val transportClosedLatch = CountDownLatch(1)
        val configuredBitrate = AtomicInteger(0)
        val configuredWidth = AtomicInteger(0)
        val configuredHeight = AtomicInteger(0)
        val configuredFps = AtomicInteger(0)

        val deviceJson = """
            {"brand":"samsung","model":"SM-S947B","osVersion":"17","sdkInt":37,"displayWidthPx":1080,"displayHeightPx":2340}
        """.trimIndent()

        var handle = 0L
        val cb = object : CarSessionCallback {
            override fun onLog(line: String) {}
            override fun onLogBytes(dir: String, bytes: ByteArray) {}
            override fun isVerboseLogging(): Boolean = false
            override fun getVideoBitrateKbps(): Int = 0 // Auto (match car)
            override fun getVideoFpsPreference(): Int = 0 // Match car
            override fun isAdaptiveBitrateEnabled(): Boolean = true
            override fun queryGpsJson(): ByteArray = ByteArray(0)
            override fun checkNetworkJson(): ByteArray = ByteArray(0)
            override fun onClientInfo(carBrand: String?, carModel: String?, carId: String?) {}
            override fun onConfigureEncoder(width: Int, height: Int, fps: Int, bitRate: Int) {
                configuredWidth.set(width)
                configuredHeight.set(height)
                configuredFps.set(fps)
                configuredBitrate.set(bitRate)
                NativeBridge.carSessionMarkEncoderReady(handle, true)
                encoderConfigured.countDown()
            }
            override fun onUpdateBitrate(bitRateBps: Int) {}
            override fun onRequestKeyFrame() {}
            override fun onDisplayTouch(action: Int, x: Float, y: Float) {}
            override fun onDisplayMultiTouch(ids: IntArray, actions: IntArray, xs: FloatArray, ys: FloatArray) {}
            override fun onDisplayRedraw() {}
            override fun onCarKey(androidKeyCode: Int) {}
            override fun onCloseAa() {}
            override fun onStreaming() { streamingLatch.countDown() }
            override fun onTransportClosed(reason: String) { transportClosedLatch.countDown() }
            override fun onMirrorFrameStats(size: Int) {}
            override fun onMirrorFrameDropped(count: Long) {}
        }

        handle = NativeBridge.carSessionCreate(deviceJson, cb)
        assertTrue("carSessionCreate failed", handle != 0L)

        val usbIo = object : UsbIoBridge {
            override fun read(maxLen: Int): ByteArray? {
                if (closedFlag.get()) return null
                return try {
                    val chunk = rxQueue.poll(50, TimeUnit.MILLISECONDS)
                    when {
                        closedFlag.get() -> null
                        chunk != null -> chunk
                        else -> {
                            // Keep waiting while open by looping until data or close
                            while (!closedFlag.get()) {
                                val next = rxQueue.poll(50, TimeUnit.MILLISECONDS)
                                if (next != null) return next
                            }
                            null
                        }
                    }
                } catch (_: InterruptedException) {
                    null
                }
            }

            override fun write(data: ByteArray): Boolean {
                if (closedFlag.get()) return false
                synchronized(txWire) { txWire.write(data) }
                return true
            }

            override fun close() {
                closedFlag.set(true)
            }
        }

        assertTrue(NativeBridge.carSessionStartCableIo(handle, true, usbIo))

        // Replay exact Geely Emgrand 2027 Neusoft/QDriveLink handshake sequence
        rxQueue.put(
            buildQd5a5aJsonFrame(
                0,
                """{"CMD":"CAR_INFO","PARA":{"Version":"2.0","CarWidth":1760,"CarHeight":720,"MirrorTypeReq":2,"CarType":"2CC","CarFeature":{"legal_app_watch":1}}}""",
            ),
        )
        rxQueue.put(
            buildQd5a5aJsonFrame(
                0,
                """{"CMD":"VIDEO_SUP_REQ","PARA":{"VideoFormat":3}}""",
            ),
        )
        rxQueue.put(
            buildQd5a5aJsonFrame(
                0,
                """{"CMD":"VIDEO_ARGS","PARA":{"EncodingType":3,"FrameRate":60,"BitRate":3801600,"FrameInterval":2}}""",
            ),
        )
        rxQueue.put(
            buildQd5a5aJsonFrame(
                0,
                """{"CMD":"VIDEO_CTRL","PARA":{"PlayStatus":1}}""",
            ),
        )

        assertTrue("encoder did not configure within 3s", encoderConfigured.await(3, TimeUnit.SECONDS))
        assertTrue("streaming did not start within 3s", streamingLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1760, configuredWidth.get())
        assertEquals(720, configuredHeight.get())
        assertEquals(60, configuredFps.get())
        // v3.4.0: Auto matches car VIDEO_ARGS 1:1 (3,801,600 bps, clamped 3.0..6.0 Mbps)
        // so Geely QDriveLink never stalls on sustained 1-hour drives.
        assertEquals(3_801_600, configuredBitrate.get())

        // Blast 120 H.264 frames (SPS/PPS + IDR + P-frames) across JNI
        val spsPps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        val idr = ByteArray(1024).apply { this[3] = 1; this[4] = 0x65 }
        val pFrame = ByteArray(512).apply { this[3] = 1; this[4] = 0x41 }

        NativeBridge.carSessionOnEncodedFrame(handle, spsPps, true, false)
        for (i in 0 until 120) {
            val key = i % 30 == 0
            NativeBridge.carSessionOnEncodedFrame(handle, if (key) idr else pFrame, false, key)
        }
        Thread.sleep(100)

        NativeBridge.carSessionStop(handle)
        assertTrue("transport did not close cleanly", transportClosedLatch.await(3, TimeUnit.SECONDS))
        assertTrue("UsbIoBridge.close() was not invoked on stop", closedFlag.get())

        val wireText = synchronized(txWire) { txWire.toString(Charsets.ISO_8859_1.name()) }
        assertTrue("missing PHONE_INFO TX", wireText.contains("PHONE_INFO"))
        assertTrue("missing VIDEO_SUP_RSP TX", wireText.contains("VIDEO_SUP_RSP"))
        assertTrue("missing soft-close VIDEO_CTRL PlayStatus=0 TX", wireText.contains("\"PlayStatus\":0"))

        NativeBridge.carSessionDestroy(handle)
    }

    @Test
    fun rapidRelayHostStartStopAcrossJniNeverHitsAddressInUse() {
        val cb = object : RelayHostCallback {
            override fun onLog(line: String) {}
            override fun isAaServerRunning(): Boolean = true
            override fun onNeedsAaServer() {}
            override fun onClientConnected(peer: String) {}
            override fun onClientDisconnected(peer: String) {}
            override fun onBadPin(peer: String) {}
        }
        for (i in 0 until 10) {
            val h = NativeBridge.relayHostStart("4821", "StressPhone-$i", cb)
            assertTrue("relayHostStart failed on cycle #$i (EADDRINUSE regression)", h != 0L)
            NativeBridge.relayHostDestroy(h)
        }
    }
}
