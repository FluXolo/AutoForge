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

    /** Exposes synchronized read/write/close operations to Rust via JNI. */
    fun toIoBridge(): UsbIoBridge = object : UsbIoBridge {
        private var readBuf = ByteArray(16 * 1024)

        override fun read(maxLen: Int): ByteArray? {
            if (closed || detached) return null
            val targetLen = maxLen.coerceIn(1, 64 * 1024)
            if (readBuf.size < targetLen) {
                readBuf = ByteArray(targetLen)
            }
            return try {
                val n = input.read(readBuf, 0, targetLen)
                if (n < 0) ByteArray(0) else readBuf.copyOf(n)
            } catch (_: IOException) {
                null
            } catch (_: Exception) {
                null
            }
        }

        override fun write(data: ByteArray): Boolean {
            if (closed || detached) return false
            return try {
                output.write(data)
                output.flush()
                true
            } catch (_: IOException) {
                false
            } catch (_: Exception) {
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
        runCatching { input.close() }
        runCatching { output.close() }
        runCatching { pfd.close() }
    }

    companion object {
        private const val TAG = "UsbAccessoryConnection"

        fun open(context: Context, accessory: UsbAccessory): UsbAccessoryConnection? {
            val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val pfd = try {
                usbManager.openAccessory(accessory)
            } catch (e: Exception) {
                Log.w(TAG, "openAccessory threw -- treating as not attached", e)
                null
            } ?: return null
            return UsbAccessoryConnection(pfd, accessory)
        }
    }
}
