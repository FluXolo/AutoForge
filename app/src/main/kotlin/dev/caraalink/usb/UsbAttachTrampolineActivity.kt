package dev.caraalink.usb

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import dev.caraalink.service.UsbLinkForegroundService

/**
 * Invisible, zero-animation trampoline that receives Android's
 * [UsbManager.ACTION_USB_ACCESSORY_ATTACHED] intent, hands the permitted car
 * accessory straight to [UsbLinkForegroundService], and finishes in <5 ms.
 *
 * Eliminates the visible AutoForge window flash on every plug-in and prevents
 * MainActivity from ever covering Android Auto Settings during Shizuku tap-start.
 */
class UsbAttachTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleAttach(intent)
        finish()
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    private fun handleAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val fromRecents = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (fromRecents) return
        @Suppress("DEPRECATION")
        val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)
            ?: getSystemService(UsbManager::class.java)?.accessoryList?.firstOrNull()
            ?: return
        val key = "${accessory.manufacturer}:${accessory.model}:${accessory.version}"
        val now = SystemClock.elapsedRealtime()
        if (key == lastAttachKey && now - lastAttachMs < 2_000L && UsbLinkForegroundService.hasLiveCableSession()) {
            Log.i(TAG, "ignoring duplicate USB attach within 2s while session is live ($key)")
            return
        }
        lastAttachKey = key
        lastAttachMs = now
        Log.i(TAG, "silent USB attach -> starting UsbLinkForegroundService for ${accessory.manufacturer}/${accessory.model}")
        val serviceIntent = Intent(this, UsbLinkForegroundService::class.java)
            .setAction(UsbLinkForegroundService.ACTION_START_SESSION)
            .putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
        runCatching { startForegroundService(serviceIntent) }
            .onFailure { Log.w(TAG, "startForegroundService failed from trampoline", it) }
    }

    companion object {
        private const val TAG = "UsbAttachTrampoline"
        @Volatile private var lastAttachKey: String? = null
        @Volatile private var lastAttachMs: Long = 0L
    }
}
