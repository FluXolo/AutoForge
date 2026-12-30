package dev.caraalink.diagnostics

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.PowerManager
import dev.caraalink.BuildConfig
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.relay.AutoPilotWireless
import dev.caraalink.relay.BleAutoPilot
import dev.caraalink.relay.RelayManager
import dev.caraalink.relay.RelayStateHolder
import dev.caraalink.settings.AppSettings

enum class PreFlightStatus { OK, WARN, FAIL }

enum class PreFlightFix {
    PROBE_USB,
    GRANT_SHIZUKU,
    OPEN_SHIZUKU,
    START_AA_SERVER,
    FIX_BATTERY,
    FIX_POWER_SAVE,
    REQUEST_WIRELESS_PERMS,
    OPEN_BT_SETTINGS,
    ENABLE_SET_AND_FORGET,
}

data class PreFlightItem(
    val id: String,
    val title: String,
    val detail: String,
    val status: PreFlightStatus,
    val fix: PreFlightFix? = null,
)

data class PreFlightReport(
    val role: AppSettings.DeviceRole,
    val items: List<PreFlightItem>,
) {
    val okCount: Int get() = items.count { it.status == PreFlightStatus.OK }
    val issueCount: Int get() = items.count { it.status != PreFlightStatus.OK }
    val allReady: Boolean get() = issueCount == 0
}

/**
 * Live role-aware cockpit pre-flight checklist and diagnostic snapshot generator.
 * Surfaces exact readiness for USB, Shizuku, Android Auto server, Battery optimization,
 * Bluetooth/BLE Auto-Pilot, Wi-Fi 5 GHz band, and Set & Forget standby.
 */
object PreFlightChecker {

    fun requiredWirelessPermissions(role: AppSettings.DeviceRole): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            if (role == AppSettings.DeviceRole.POCKET_PHONE) {
                add(Manifest.permission.BLUETOOTH_SCAN)
            } else if (role == AppSettings.DeviceRole.CAR_DONGLE) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
    }.toTypedArray()

    fun evaluate(context: Context, serverRunningOverride: Boolean? = null): PreFlightReport {
        val app = context.applicationContext
        val role = AppSettings.deviceRole(app)
        val items = mutableListOf<PreFlightItem>()

        // 1. USB Car Accessory (Single Phone or Spare Car Dongle)
        val powerSnap = dev.caraalink.service.PowerSaveGuard.snapshot(app)
        if (role != AppSettings.DeviceRole.POCKET_PHONE) {
            val usb = app.getSystemService(UsbManager::class.java)
            val accs = runCatching { usb?.accessoryList }.getOrNull().orEmpty()
            val acc = accs.firstOrNull()
            when {
                acc == null -> items.add(
                    PreFlightItem(
                        id = "usb",
                        title = "USB Car Link",
                        detail = when {
                            powerSnap.anyPowerPlugged && powerSnap.powerSaveActive ->
                                "Cable charging only — Power Saving Mode blocked car USB handshake"
                            powerSnap.anyPowerPlugged ->
                                "USB power detected (charge-only) · Tap to reset USB port & re-detect car"
                            else -> "Plug into car USB data port (not charge-only)"
                        },
                        status = if (powerSnap.anyPowerPlugged) PreFlightStatus.FAIL else PreFlightStatus.WARN,
                        fix = PreFlightFix.PROBE_USB,
                    ),
                )
                usb?.hasPermission(acc) == true -> items.add(
                    PreFlightItem(
                        id = "usb",
                        title = "USB Car Link",
                        detail = "${acc.manufacturer.ifBlank { "Car" }} ${acc.model} · Ready".trim(),
                        status = PreFlightStatus.OK,
                    ),
                )
                else -> items.add(
                    PreFlightItem(
                        id = "usb",
                        title = "USB Car Link",
                        detail = "${acc.manufacturer.ifBlank { "Car" }} detected · Tap to approve USB",
                        status = PreFlightStatus.FAIL,
                        fix = PreFlightFix.PROBE_USB,
                    ),
                )
            }
        }

        // 2. Shizuku Automation (Zero-popup Wi-Fi join + auto AA start/stop + Kiosk dim)
        val shizukuStatus = HeadUnitAutoStart.status(app)
        val shizukuReady = HeadUnitAutoStart.isShizukuReady()
        items.add(
            when {
                shizukuReady -> PreFlightItem(
                    id = "shizuku",
                    title = "Shizuku Automation",
                    detail = if (role == AppSettings.DeviceRole.CAR_DONGLE) {
                        "Connected · Radio wake & Kiosk dim ready"
                    } else {
                        "Connected · Silent AA start/stop & pocket Wi-Fi join"
                    },
                    status = PreFlightStatus.OK,
                )
                shizukuStatus == HeadUnitAutoStart.Status.NEEDS_PERMISSION -> PreFlightItem(
                    id = "shizuku",
                    title = "Shizuku Automation",
                    detail = "Permission not granted yet",
                    status = PreFlightStatus.FAIL,
                    fix = PreFlightFix.GRANT_SHIZUKU,
                )
                else -> PreFlightItem(
                    id = "shizuku",
                    title = "Shizuku Automation",
                    detail = "Optional but recommended for zero-touch background start",
                    status = PreFlightStatus.WARN,
                    fix = PreFlightFix.OPEN_SHIZUKU,
                )
            },
        )

        // 3. Projection Interface / Head Unit Server (Main Phone / Single Phone)
        if (role != AppSettings.DeviceRole.CAR_DONGLE) {
            val projMode = AppSettings.projectionMode(app)
            if (projMode == AppSettings.ProjectionMode.BETTERAUTO_COCKPIT) {
                items.add(
                    PreFlightItem(
                        id = "aa_server",
                        title = "BetterAuto Cockpit",
                        detail = "Built-in car launcher ready · No Android Auto server needed",
                        status = PreFlightStatus.OK,
                    ),
                )
            } else {
                val aaRunning = serverRunningOverride ?: AndroidAutoServer.isRunning()
                items.add(
                    PreFlightItem(
                        id = "aa_server",
                        title = if (projMode == AppSettings.ProjectionMode.BETTERAUTO_APP) "BetterAuto Companion" else "Android Auto Server",
                        detail = if (aaRunning) {
                            "Listening on 127.0.0.1:${AndroidAutoServer.PORT}"
                        } else if (shizukuReady && HeadUnitAutoStart.enabled(app)) {
                            "Idle (Shizuku silent background start ready)"
                        } else {
                            "Off · Tap Start or enable Shizuku auto-start"
                        },
                        status = when {
                            aaRunning -> PreFlightStatus.OK
                            shizukuReady && HeadUnitAutoStart.enabled(app) -> PreFlightStatus.OK
                            else -> PreFlightStatus.WARN
                        },
                        fix = if (aaRunning) null else PreFlightFix.START_AA_SERVER,
                    ),
                )
            }
        }

        // 4. Unrestricted Battery & System Power Saving Mode
        val pm = app.getSystemService(PowerManager::class.java)
        val unrestricted = pm?.isIgnoringBatteryOptimizations(app.packageName) ?: true
        if (powerSnap.powerSaveActive) {
            items.add(
                PreFlightItem(
                    id = "power_save",
                    title = "Power Saving Mode",
                    detail = if (shizukuReady) {
                        "ON · Cuts off car USB after ~1s — tap Fix to turn off via Shizuku"
                    } else {
                        "ON · Samsung/Android Power Saving drops car USB after ~1s — turn OFF"
                    },
                    status = PreFlightStatus.FAIL,
                    fix = PreFlightFix.FIX_POWER_SAVE,
                ),
            )
        }
        items.add(
            PreFlightItem(
                id = "battery",
                title = "Unrestricted Battery",
                detail = if (unrestricted) {
                    "Allowed · Background standby protected"
                } else {
                    "Restricted · Android may sleep AutoForge in pocket"
                },
                status = if (unrestricted) PreFlightStatus.OK else PreFlightStatus.FAIL,
                fix = if (unrestricted) null else PreFlightFix.FIX_BATTERY,
            ),
        )

        // 5. Bluetooth + BLE Auto-Pilot (Pocket / Dongle)
        if (role != AppSettings.DeviceRole.NORMAL) {
            val bm = app.getSystemService(BluetoothManager::class.java)
            val btOn = bm?.adapter?.isEnabled == true
            val blePermOk = if (role == AppSettings.DeviceRole.CAR_DONGLE) {
                BleAutoPilot.hasBleAdvertisePermission(app)
            } else {
                BleAutoPilot.hasBleScanPermission(app)
            }
            val btConnectOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            items.add(
                when {
                    !btOn -> PreFlightItem(
                        id = "ble_bt",
                        title = "Bluetooth & BLE Beacon",
                        detail = "Bluetooth is OFF — turn on for automatic handoff",
                        status = PreFlightStatus.FAIL,
                        fix = PreFlightFix.OPEN_BT_SETTINGS,
                    )
                    !blePermOk || !btConnectOk -> PreFlightItem(
                        id = "ble_bt",
                        title = "Bluetooth & BLE Beacon",
                        detail = "Missing Bluetooth/BLE permission for zero-pairing wake",
                        status = PreFlightStatus.FAIL,
                        fix = PreFlightFix.REQUEST_WIRELESS_PERMS,
                    )
                    else -> PreFlightItem(
                        id = "ble_bt",
                        title = "Bluetooth & BLE Beacon",
                        detail = if (RelayStateHolder.state.bleBeaconActive) {
                            "Active · Encrypted BLE + BT handoff ready"
                        } else {
                            "Ready · BLE zero-pairing & Classic BT supported"
                        },
                        status = PreFlightStatus.OK,
                    )
                },
            )

            // 6. Wi-Fi & 5 GHz Band
            val wifiPermOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
            } else {
                app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            }
            val has5G = RelayManager.is5GHzSupported(app)
            val activeBand = RelayStateHolder.state.wifiBandInfo ?: RelayManager.activeWifiBandSummary(app)
            items.add(
                when {
                    !wifiPermOk -> PreFlightItem(
                        id = "wifi_band",
                        title = "Wi-Fi & 5 GHz Band",
                        detail = "Grant Nearby Wi-Fi permission for Auto-Pilot hotspot",
                        status = PreFlightStatus.FAIL,
                        fix = PreFlightFix.REQUEST_WIRELESS_PERMS,
                    )
                    else -> PreFlightItem(
                        id = "wifi_band",
                        title = "Wi-Fi & 5 GHz Band",
                        detail = activeBand ?: if (has5G) "5 GHz capable · Low-latency lock ready" else "2.4 GHz hardware · Low-latency lock ready",
                        status = PreFlightStatus.OK,
                    )
                },
            )

            // 7. Set & Forget Standby Status
            val relayState = RelayStateHolder.state
            val setAndForgetOk = if (role == AppSettings.DeviceRole.POCKET_PHONE) {
                AppSettings.autoPilotEnabled(app) &&
                    AppSettings.autoPilotBleEnabled(app) &&
                    AppSettings.pocketAlwaysReady(app) &&
                    (relayState.hostRunning || relayState.autoPilotActive || BleAutoPilot.hasBleScanPermission(app))
            } else {
                AppSettings.autoPilotEnabled(app) &&
                    AppSettings.autoPilotBleEnabled(app) &&
                    AppSettings.dongleAutoWakeOnPower(app)
            }
            items.add(
                PreFlightItem(
                    id = "set_and_forget",
                    title = "Set & Forget Automation",
                    detail = if (setAndForgetOk) {
                        if (role == AppSettings.DeviceRole.POCKET_PHONE) {
                            if (relayState.clientConnected) {
                                "Connected to Car Dongle"
                            } else {
                                "Armed · Wakes automatically when you enter car"
                            }
                        } else {
                            if (AutoPilotWireless.isDongleActive()) {
                                "Running · Broadcasting BLE + Hotspot to Main Phone"
                            } else {
                                "Armed · Auto-starts when car USB powers on"
                            }
                        }
                    } else {
                        "Tap Enable Set & Forget for zero-step driving"
                    },
                    status = if (setAndForgetOk) PreFlightStatus.OK else PreFlightStatus.WARN,
                    fix = if (setAndForgetOk) null else PreFlightFix.ENABLE_SET_AND_FORGET,
                ),
            )
        }

        return PreFlightReport(role = role, items = items)
    }

    /** Formats a safe diagnostic snapshot (no raw PIN!) included inside exported log zips. */
    fun formatReportText(context: Context): String {
        val app = context.applicationContext
        val report = evaluate(app)
        val pinDigestPrefix = runCatching {
            NativeBridge.relayPinDigestHex(AppSettings.relayPin(app)).take(8)
        }.getOrDefault("unknown")
        val usb = app.getSystemService(UsbManager::class.java)
        val accs = runCatching { usb?.accessoryList }.getOrNull().orEmpty()
            .joinToString("; ") { "${it.manufacturer}/${it.model} (perm=${usb?.hasPermission(it)})" }
            .ifBlank { "none" }
        val ips = RelayManager.localLanIps().joinToString(", ").ifBlank { "none" }
        val rState = RelayStateHolder.state
        val powerSnap = dev.caraalink.service.PowerSaveGuard.snapshot(app)
        return buildString {
            appendLine("=== AutoForge Pre-Flight Diagnostic Snapshot ===")
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_SHA})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT})")
            appendLine("Power: ${powerSnap.logLine()} autoPausePowerSave=${AppSettings.autoPausePowerSave(app)}")
            appendLine("Role: ${report.role.name}")
            appendLine("PIN Digest Prefix (match both phones): $pinDigestPrefix")
            appendLine("Auto-Pilot: enabled=${AppSettings.autoPilotEnabled(app)} ble=${AppSettings.autoPilotBleEnabled(app)} band=${AppSettings.autoPilotWifiBand(app)} 5GHzSupported=${RelayManager.is5GHzSupported(app)}")
            appendLine("Set & Forget: pocketAlwaysReady=${AppSettings.pocketAlwaysReady(app)} donglePowerWake=${AppSettings.dongleAutoWakeOnPower(app)} kioskDim=${AppSettings.dongleKioskDim(app)}")
            appendLine("Relay Live: hostRunning=${rState.hostRunning} autoPilotActive=${rState.autoPilotActive} bleActive=${rState.bleBeaconActive} clientConnected=${rState.clientConnected} peer=${rState.connectedPeer} band=${rState.wifiBandInfo} err=${rState.lastError}")
            appendLine("Local LAN/AP IPs: $ips")
            appendLine("USB Accessories: $accs")
            appendLine("Shizuku: ready=${HeadUnitAutoStart.isShizukuReady()} uid=${HeadUnitAutoStart.shizukuUid()} enabled=${HeadUnitAutoStart.enabled(app)} silentOnly=${AppSettings.shizukuSilentOnly(app)} lastMethod='${HeadUnitAutoStart.lastMethod}' status=${HeadUnitAutoStart.status(app)}")
            appendLine("Projection Mode: ${AppSettings.projectionMode(app).name}")
            appendLine("AA Server 5277 listening: ${AndroidAutoServer.isRunning()}")
            appendLine("--- Checklist (${report.okCount}/${report.items.size} OK) ---")
            for (item in report.items) {
                appendLine("[${item.status.name}] ${item.title}: ${item.detail}")
            }
        }
    }
}
