package dev.caraalink.service

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.preference.PreferenceManager
import dev.caraalink.MainActivity
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.settings.AppSettings
import java.util.Locale

/**
 * Protects car USB / AOA sessions against Android & Samsung One UI Power Saving Mode
 * (`low_power = 1`), which throttles CPU to 70%, restricts background services, and frequently
 * causes USB accessories (Neusoft QDriveLink / CarbitLink) to connect for ~1 second and drop
 * back to charge-only mode.
 *
 * Capabilities:
 * - Real-time inspection of Power Saving state, USB VBUS charging presence, battery temperature,
 *   and thermal throttling level.
 * - Opt-in (default ON when Shizuku is granted) automatic pause of Power Saving Mode while
 *   connected to the car via allowlisted `settings put global low_power 0` (restored cleanly
 *   when the drive ends if AutoForge was the one that paused it).
 * - One-tap & automatic USB Gadget recovery (`svc usb resetUsbGadget` via Shizuku) when the
 *   phone is receiving USB power from the car head unit (`BATTERY_PLUGGED_USB`) but AOA has
 *   dropped out of `UsbManager.accessoryList`.
 */
object PowerSaveGuard {

    private const val PREF_PAUSED_BY_US = "power_save_paused_by_autoforge"
    private const val PREF_LAST_USB_RESET_MS = "last_usb_gadget_reset_ms"
    private const val USB_RESET_COOLDOWN_MS = 6_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val lock = Any()

    data class PowerSnapshot(
        val powerSaveActive: Boolean,
        val usbPlugged: Boolean,
        val anyPowerPlugged: Boolean,
        val batteryPct: Int,
        val tempC: Float,
        val thermalName: String,
    ) {
        fun logLine(): String =
            "powerSave=$powerSaveActive usbPlugged=$usbPlugged plugged=$anyPowerPlugged " +
                "battery=$batteryPct% temp=${String.format(Locale.US, "%.1f", tempC)}C thermal=$thermalName"
    }

    data class UsbRecoveryResult(
        val ok: Boolean,
        val powerSaveDisabled: Boolean,
        val gadgetReset: Boolean,
        val detail: String,
    )

    fun isPowerSaveActive(context: Context): Boolean =
        runCatching {
            context.applicationContext.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)

    fun isUsbCablePowered(context: Context): Boolean {
        val status = runCatching {
            context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        return (plugged and (BatteryManager.BATTERY_PLUGGED_USB or BatteryManager.BATTERY_PLUGGED_AC)) != 0
    }

    fun snapshot(context: Context): PowerSnapshot {
        val app = context.applicationContext
        val pm = app.getSystemService(PowerManager::class.java)
        val powerSave = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (runCatching { pm?.currentThermalStatus ?: 0 }.getOrDefault(0)) {
                PowerManager.THERMAL_STATUS_NONE -> "NONE"
                PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
                else -> "UNKNOWN"
            }
        } else {
            "N/A"
        }
        val bat = runCatching {
            app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val plugged = bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = (bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100).coerceAtLeast(1)
        val pct = if (level >= 0) (level * 100) / scale else -1
        val tempC = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        return PowerSnapshot(
            powerSaveActive = powerSave,
            usbPlugged = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0,
            anyPowerPlugged = plugged != 0,
            batteryPct = pct,
            tempC = tempC,
            thermalName = thermal,
        )
    }

    fun openBatterySaverSettings(context: Context) {
        val intents = listOf(
            Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in intents) {
            val ok = runCatching {
                context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (ok) return
        }
    }

    /**
     * Called when a car session or Car Bluetooth pre-warm starts.
     * If Power Saving Mode is active and the user enabled Auto-Pause Power Saving with Shizuku,
     * turns Power Saving off for the duration of the drive so One UI does not cut off USB AOA.
     */
    fun onCarDriveStarted(context: Context): Boolean {
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "power-guard")
        val snap = snapshot(app)
        log.log("drive started: ${snap.logLine()}")
        if (!snap.powerSaveActive) return false
        if (!AppSettings.autoPausePowerSave(app)) {
            log.log("Power Saving Mode is ON (auto-pause disabled by user) -- encoder will throttle to safe 30fps")
            return false
        }
        if (!HeadUnitAutoStart.isShizukuReady()) {
            log.log("Power Saving Mode is ON but Shizuku is not ready -- encoder will throttle to safe 30fps")
            return false
        }
        return disablePowerSaveInternal(app, rememberToRestore = true, log = log)
    }

    /**
     * Called when the car link shuts down cleanly after unplug.
     * Restores Power Saving Mode ONLY if AutoForge itself paused it for this drive.
     */
    fun onCarDriveEnded(context: Context) {
        val app = context.applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        if (!prefs.getBoolean(PREF_PAUSED_BY_US, false)) return
        prefs.edit().putBoolean(PREF_PAUSED_BY_US, false).apply()
        if (!AppSettings.autoPausePowerSave(app) || !HeadUnitAutoStart.isShizukuReady()) return
        val log = DiagnosticLogger(app, "power-guard")
        val ok = HeadUnitAutoStart.setPowerSaveModeViaShizuku(app, enable = true)
        log.log("drive ended: restored Power Saving Mode -> ok=$ok nowActive=${isPowerSaveActive(app)}")
    }

    /** One-tap fix from HomeScreen / PreFlight card to disable Power Saving immediately via Shizuku. */
    fun disablePowerSaveNow(context: Context): Boolean {
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "power-guard")
        if (!isPowerSaveActive(app)) return true
        if (!HeadUnitAutoStart.isShizukuReady()) return false
        return disablePowerSaveInternal(app, rememberToRestore = false, log = log)
    }

    private fun disablePowerSaveInternal(
        app: Context,
        rememberToRestore: Boolean,
        log: DiagnosticLogger,
    ): Boolean = synchronized(lock) {
        val ok = HeadUnitAutoStart.setPowerSaveModeViaShizuku(app, enable = false)
        val stillOn = isPowerSaveActive(app)
        val disabled = ok && !stillOn
        if (disabled && rememberToRestore) {
            PreferenceManager.getDefaultSharedPreferences(app)
                .edit()
                .putBoolean(PREF_PAUSED_BY_US, true)
                .apply()
        }
        log.log("Shizuku pause Power Saving -> cmdOk=$ok stillActive=$stillOn rememberRestore=$rememberToRestore")
        disabled
    }

    /**
     * Recovers a car USB port that is supplying power (`BATTERY_PLUGGED_USB` / charging)
     * but stuck in charge-only mode (empty `UsbManager.accessoryList`), typically after
     * Samsung Power Saving Mode interrupted the initial AOA handshake.
     *
     * 1. Turns off Power Saving Mode via Shizuku if active and allowed.
     * 2. Logs `sys.usb.state`.
     * 3. Executes `svc usb resetUsbGadget` via allowlisted Shizuku shell command so the
     *    car head unit immediately re-enumerates AOA without physically unplugging.
     * 4. Re-probes `UsbManager.accessoryList` at 1.5s, 3.0s, and 5.0s.
     */
    fun recoverStuckUsbPort(context: Context, forceReset: Boolean = false): UsbRecoveryResult {
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "power-guard")
        val snap = snapshot(app)
        val usbStateBefore = if (HeadUnitAutoStart.isShizukuReady()) {
            HeadUnitAutoStart.readUsbStateViaShizuku(app)
        } else {
            "shizuku-offline"
        }
        log.log("recoverStuckUsbPort: ${snap.logLine()} sys.usb.state='$usbStateBefore'")

        var disabledPs = false
        if (snap.powerSaveActive) {
            if (HeadUnitAutoStart.isShizukuReady()) {
                disabledPs = disablePowerSaveInternal(app, rememberToRestore = AppSettings.autoPausePowerSave(app), log = log)
            } else {
                return UsbRecoveryResult(
                    ok = false,
                    powerSaveDisabled = false,
                    gadgetReset = false,
                    detail = "Power Saving Mode is ON — turn it off in Battery settings and replug the USB cable.",
                )
            }
        }

        val usb = app.getSystemService(UsbManager::class.java)
        val alreadyListed = runCatching { usb?.accessoryList }.getOrNull().orEmpty().isNotEmpty()
        if (alreadyListed && !forceReset) {
            MainActivity.probeAttachedUsbAccessory(app, acceptAny = true)
            return UsbRecoveryResult(
                ok = true,
                powerSaveDisabled = disabledPs,
                gadgetReset = false,
                detail = if (disabledPs) "Paused Power Saving and connecting to car USB..." else "Car USB accessory found — connecting...",
            )
        }

        if (!HeadUnitAutoStart.isShizukuReady()) {
            return UsbRecoveryResult(
                ok = false,
                powerSaveDisabled = disabledPs,
                gadgetReset = false,
                detail = if (snap.anyPowerPlugged) {
                    "USB cable is charging only (no car data). Check cable or turn off Power Saving and replug."
                } else {
                    "No car USB accessory detected. Plug into the car's USB data port."
                },
            )
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        val now = System.currentTimeMillis()
        val lastReset = prefs.getLong(PREF_LAST_USB_RESET_MS, 0L)
        if (!forceReset && now - lastReset < USB_RESET_COOLDOWN_MS) {
            return UsbRecoveryResult(
                ok = true,
                powerSaveDisabled = disabledPs,
                gadgetReset = false,
                detail = "USB port reset already in progress — waiting for car handshake...",
            )
        }
        prefs.edit().putLong(PREF_LAST_USB_RESET_MS, now).apply()

        val resetOk = HeadUnitAutoStart.resetUsbGadgetViaShizuku(app)
        log.log("svc usb resetUsbGadget -> ok=$resetOk")
        if (resetOk) {
            // Schedule automatic accessory probes after the car finishes re-enumerating AOA.
            for (delayMs in longArrayOf(1_500L, 3_000L, 5_000L)) {
                main.postDelayed({
                    val cur = runCatching { app.getSystemService(UsbManager::class.java)?.accessoryList }
                        .getOrNull().orEmpty()
                    if (cur.isNotEmpty()) {
                        log.log("post-reset USB probe (${delayMs}ms) found ${cur.size} accessory(ies) -> connecting!")
                        MainActivity.probeAttachedUsbAccessory(app, acceptAny = true)
                    }
                }, delayMs)
            }
        }
        val msg = when {
            resetOk && disabledPs -> "Paused Power Saving & reset USB port — re-detecting car..."
            resetOk -> "Reset USB port — waiting for car handshake..."
            disabledPs -> "Paused Power Saving — replug USB cable if car does not reconnect."
            else -> "Could not reset USB port — unplug and replug the car USB cable."
        }
        return UsbRecoveryResult(
            ok = resetOk || disabledPs,
            powerSaveDisabled = disabledPs,
            gadgetReset = resetOk,
            detail = msg,
        )
    }

    /**
     * Pure helper for unit tests: computes safe encoder parameters when Power Saving Mode
     * is active (throttling CPU to 70% on Samsung One UI).
     */
    fun safeEncoderParams(
        requestedFps: Int,
        requestedBitRateBps: Int,
        powerSaveActive: Boolean,
    ): Pair<Int, Int> {
        if (!powerSaveActive) return requestedFps to requestedBitRateBps
        val safeFps = requestedFps.coerceIn(15, 30)
        val safeBitRate = requestedBitRateBps.coerceIn(1_200_000, 2_500_000)
        return safeFps to safeBitRate
    }
}
