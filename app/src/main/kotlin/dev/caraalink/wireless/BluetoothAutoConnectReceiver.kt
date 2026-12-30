package dev.caraalink.wireless

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings

/**
 * Opt-in receiver for [BluetoothDevice.ACTION_ACL_CONNECTED].
 *
 * - In **Pocket Phone** role: starts Pocket Relay (Classic + Auto-Pilot BT listener).
 * - In **Normal** role:
 *   - If *Pre-warm AA on Car Bluetooth* is enabled, silently starts Android Auto's
 *     Head Unit Server via Shizuku before the cable is plugged in (no Wi-Fi scan).
 *   - ONLY starts wireless car scanning when *Auto-search for wireless car* is
 *     explicitly toggled ON (default OFF so USB-only cars never spin searching).
 */
class BluetoothAutoConnectReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        if (!AppSettings.btAutoConnectEnabled(context)) return
        val targetAddr = AppSettings.btAutoConnectAddress(context) ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        val addr = runCatching { device.address }.getOrNull() ?: return
        if (!addr.equals(targetAddr, ignoreCase = true)) return

        val snap = ConnectionStateHolder.snapshot
        if (snap.link == CarLink.CABLE) {
            Log.i(TAG, "BT car $addr connected, skipping wireless because USB cable is active")
            return
        }

        val role = AppSettings.deviceRole(context)
        val logger = DiagnosticLogger(context, "bt-auto")
        logger.log("BT ACL_CONNECTED matched car $addr -> role=$role")

        when (role) {
            AppSettings.DeviceRole.POCKET_PHONE -> {
                val svc = Intent(context, UsbLinkForegroundService::class.java)
                    .setAction(UsbLinkForegroundService.ACTION_START_POCKET_RELAY)
                runCatching { context.startForegroundService(svc) }
                    .onFailure { logger.log("startForegroundService(pocket) failed: $it") }
            }
            AppSettings.DeviceRole.CAR_DONGLE -> {
                logger.log("BT ACL_CONNECTED ignored in CAR_DONGLE role (USB attach starts Auto-Pilot)")
            }
            AppSettings.DeviceRole.NORMAL -> {
                val prewarm = AppSettings.btPrewarmAa(context) &&
                    HeadUnitAutoStart.enabled(context) &&
                    !AndroidAutoServer.isRunning()
                val needsPowerSaveGuard = dev.caraalink.service.PowerSaveGuard.isPowerSaveActive(context) &&
                    AppSettings.autoPausePowerSave(context) &&
                    HeadUnitAutoStart.isShizukuReady()
                val autoWireless = AppSettings.autoSearchWireless(context)
                if (autoWireless) {
                    val action = if (AppSettings.wirelessMode(context) == AppSettings.WirelessMode.QDLINK_WIFI) {
                        UsbLinkForegroundService.ACTION_START_WIRELESS_QD
                    } else {
                        UsbLinkForegroundService.ACTION_START_WIRELESS
                    }
                    val svc = Intent(context, UsbLinkForegroundService::class.java).setAction(action)
                    runCatching { context.startForegroundService(svc) }
                        .onFailure { logger.log("startForegroundService(wireless) failed: $it") }
                } else if (prewarm || needsPowerSaveGuard) {
                    logger.log("BT ACL_CONNECTED pre-warming car link (prewarmAa=$prewarm powerSaveGuard=$needsPowerSaveGuard)")
                    val svc = Intent(context, UsbLinkForegroundService::class.java)
                        .setAction(UsbLinkForegroundService.ACTION_PREWARM_AA)
                    runCatching { context.startForegroundService(svc) }
                        .onFailure { logger.log("startForegroundService(prewarm) failed: $it") }
                } else {
                    logger.log("BT ACL_CONNECTED: auto-search wireless is OFF and pre-warm not needed")
                }
            }
        }
    }

    companion object {
        private const val TAG = "BtAutoConnect"
    }
}
