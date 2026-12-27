package dev.caraalink.relay

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.service.UsbLinkForegroundService
import dev.caraalink.settings.AppSettings

/**
 * Receives OS-offloaded BLE Auto-Pilot scan matches even when AutoForge was closed
 * or the phone was locked in the driver's pocket.
 *
 * Wakes up Pocket Relay automatically and initiates the AES-256-GCM authenticated
 * GATT handoff so the driver needs zero manual taps.
 */
class BleAutoPilotReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_BLE_BEACON_FOUND) return
        val app = context.applicationContext
        if (!AppSettings.isMainPhoneWirelessReady(app)) return
        // Wired USB cable always wins; never wake wireless while plugged into car USB.
        if (dev.caraalink.connection.ConnectionStateHolder.snapshot.link == dev.caraalink.connection.CarLink.CABLE) return
        // Never wake or process BLE beacons while already streaming to a connected car dongle!
        if (RelayStateHolder.state.clientConnected) return

        @Suppress("DEPRECATION")
        val results = intent.getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
        if (results.isNullOrEmpty()) return

        val log = DiagnosticLogger(app, "autopilot-ble")
        log.log("OS background BLE wake received ${results.size} matching beacon(s)")

        // Ensure Pocket Relay foreground service is up so Wi-Fi + reverse tunnel stay alive.
        if (!RelayStateHolder.state.hostRunning && !RelayStateHolder.state.autoPilotActive) {
            runCatching {
                app.startForegroundService(
                    Intent(app, UsbLinkForegroundService::class.java)
                        .setAction(UsbLinkForegroundService.ACTION_START_POCKET_RELAY),
                )
            }.onFailure {
                log.log("failed to start Pocket Relay from BLE wake: ${it.message}")
            }
        }

        val pending = goAsync()
        Thread({
            try {
                for (res in results) {
                    BleAutoPilot.handleScanResult(app, res)
                }
            } finally {
                pending.finish()
            }
        }, "BLE-wake-dispatch").start()
    }

    companion object {
        const val ACTION_BLE_BEACON_FOUND = "io.github.fluxolo.rustaabridge.BLE_BEACON_FOUND"
    }
}
