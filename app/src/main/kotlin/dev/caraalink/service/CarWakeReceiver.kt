package dev.caraalink.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import dev.caraalink.MainActivity
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.relay.BleAutoPilot
import dev.caraalink.settings.AppSettings

/**
 * Zero-Touch "Set & Forget" lifecycle receiver:
 *
 * - **Spare Phone (`CAR_DONGLE`)**:
 *   - On `ACTION_POWER_CONNECTED` (car ignition turns on USB port power), immediately
 *     starts Auto-Pilot (Hotspot + BLE Beacon + Reverse Bridge) and probes attached
 *     USB car accessories — zero unlocking, zero taps.
 *   - On `ACTION_POWER_DISCONNECTED` (car turned off), signals `UsbLinkForegroundService`
 *     to shut down Auto-Pilot cleanly after a 15-second grace period (survives starter crank dips).
 *   - On `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`: resumes automatically if USB power is present.
 *
 * - **Main Phone (`POCKET_PHONE`)**:
 *   - On `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`: re-arms the OS-offloaded low-power BLE
 *     Auto-Pilot wakeup scan automatically so your pocket phone stays ready even after reboot.
 */
class CarWakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext
        val role = AppSettings.deviceRole(app)
        val log = DiagnosticLogger(app, "car-wake")

        when (role) {
            AppSettings.DeviceRole.CAR_DONGLE -> {
                if (!AppSettings.autoPilotEnabled(app) || !AppSettings.dongleAutoWakeOnPower(app)) return
                when (action) {
                    Intent.ACTION_POWER_CONNECTED -> {
                        log.log("Spare Phone USB power connected -> auto-starting Car Dongle Auto-Pilot")
                        startDongleWake(app, log)
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        log.log("Spare Phone USB power disconnected -> scheduling 15s Auto-Pilot sleep")
                        runCatching {
                            app.startService(
                                Intent(app, UsbLinkForegroundService::class.java)
                                    .setAction(UsbLinkForegroundService.ACTION_CAR_POWER_LOST),
                            )
                        }
                    }
                    Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                        if (isExternalPowerConnected(app)) {
                            log.log("Spare Phone booted on car USB power -> auto-starting Car Dongle Auto-Pilot")
                            startDongleWake(app, log)
                        }
                    }
                }
            }
            AppSettings.DeviceRole.POCKET_PHONE -> {
                if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    if (AppSettings.autoPilotEnabled(app) && AppSettings.pocketAlwaysReady(app)) {
                        val armed = BleAutoPilot.armBackgroundBleScan(app)
                        log.log("Main Phone $action -> re-armed background BLE Auto-Pilot scan=$armed")
                    }
                }
            }
            AppSettings.DeviceRole.NORMAL -> Unit
        }
    }

    private fun startDongleWake(app: Context, log: DiagnosticLogger) {
        runCatching {
            app.startForegroundService(
                Intent(app, UsbLinkForegroundService::class.java)
                    .setAction(UsbLinkForegroundService.ACTION_START_AUTOPILOT_DONGLE),
            )
        }.onFailure { log.log("startDongleWake FGS failed: ${it.message}") }
        // If QDLink USB accessory is already enumerated & permitted, kick off USB immediately too.
        runCatching { MainActivity.probeAttachedUsbAccessory(app, acceptAny = false) }
    }

    private fun isExternalPowerConnected(context: Context): Boolean {
        val status = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return plugged != 0
    }
}
