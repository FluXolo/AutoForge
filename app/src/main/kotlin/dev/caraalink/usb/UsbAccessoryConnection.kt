package dev.caraalink.usb

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.caraalink.nativebridge.UsbIoBridge
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Thin wrapper over [UsbManager.openAccessory].
 *
 * Keeps ownership of [ParcelFileDescriptor] in Android/ART so closing invokes
 * `AsynchronousCloseMonitor`, which immediately unblocks any thread stuck in
 * kernel `f_accessory.c` `read()`/`write()` and ensures `acc_release()` runs
 * cleanly on disconnect or reconnect.
 *
 * Hardened against two real-world Linux `f_accessory.c` pitfalls:
 * 1. Zero-length USB bulk packets (`n == 0`) are retried instead of treated as EOF.
 * 2. Writes larger than `16 KiB` (`BULK_BUFFER_SIZE`) are chunked so older
 *    Android 10–12 kernels never reject large H.264 IDR keyframes.
 */
class UsbAccessoryConnection private constructor(
    private val pfd: ParcelFileDescriptor,
    val accessory: UsbAccessory,
) : AutoCloseable {

    private val input = FileInputStream(pfd.fileDescriptor)
    private val output = FileOutputStream(pfd.fileDescriptor)

    @Volatile
    private var detached = false

    @Volatile
    private var closed = false

    /** Detaches ownership of the underlying native file descriptor (legacy path). */
    fun detachFd(): Int {
        check(!detached && !closed) { "USB accessory fd already detached or closed" }
        detached = true
        return pfd.detachFd()
    }

    /** Exposes read/write/close operations to Rust via JNI. */
    fun toIoBridge(): UsbIoBridge = object : UsbIoBridge {
        private var readBuf = ByteArray(USB_MAX_BULK)

        override fun read(maxLen: Int): ByteArray? {
            if (closed || detached) return null
            val targetLen = maxLen.coerceIn(1, 64 * 1024)
            if (readBuf.size < targetLen) {
                readBuf = ByteArray(targetLen)
            }
            var zeroCount = 0
            while (!closed && !detached) {
                val n = try {
                    input.read(readBuf, 0, targetLen)
                } catch (e: IOException) {
                    if (!closed) Log.w(TAG, "USB read IOException: ${e.message}")
                    return null
                } catch (e: Exception) {
                    if (!closed) Log.w(TAG, "USB read exception: $e")
                    return null
                }
                when {
                    n > 0 -> return readBuf.copyOf(n)
                    n < 0 -> return ByteArray(0) // True EOF
                    else -> {
                        // Guard against USB 2.0 Zero-Length Packet (ZLP) on 512B boundaries.
                        zeroCount++
                        if (zeroCount > 32) {
                            Log.w(TAG, "USB read returned 0 bytes 32+ times -- treating as EOF")
                            return ByteArray(0)
                        }
                    }
                }
            }
            return null
        }

        override fun write(data: ByteArray): Boolean {
            if (closed || detached) return false
            if (data.isEmpty()) return true
            return try {
                var offset = 0
                while (offset < data.size) {
                    if (closed || detached) return false
                    val chunk = minOf(USB_MAX_BULK, data.size - offset)
                    output.write(data, offset, chunk)
                    offset += chunk
                }
                output.flush()
                true
            } catch (e: IOException) {
                if (!closed) Log.w(TAG, "USB write IOException (${data.size}B): ${e.message}")
                false
            } catch (e: Exception) {
                if (!closed) Log.w(TAG, "USB write exception (${data.size}B): $e")
                false
            }
        }

        override fun close() {
            this@UsbAccessoryConnection.close()
        }
    }

    @Synchronized
    override fun close() {
        if (detached || closed) return
        closed = true
        Log.i(TAG, "closing USB accessory ${accessory.manufacturer}/${accessory.model}")
        runCatching { input.close() }
        runCatching { output.close() }
        runCatching { pfd.close() }
    }

    companion object {
        private const val TAG = "UsbAccessoryConnection"
        private const val USB_MAX_BULK = 16 * 1024

        fun open(context: Context, accessory: UsbAccessory): UsbAccessoryConnection? {
            val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val pfd = try {
                usbManager.openAccessory(accessory)
            } catch (e: Exception) {
                Log.w(TAG, "openAccessory threw -- treating as not attached", e)
                null
            } ?: return null
            Log.i(TAG, "opened USB accessory ${accessory.manufacturer}/${accessory.model}")
            return UsbAccessoryConnection(pfd, accessory)
        }
    }
}
