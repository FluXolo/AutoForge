package dev.caraalink.relay

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-BT-Pairing BLE Auto-Pilot Beacon + Authenticated GATT Handoff.
 *
 * - **Spare Phone (Car Dongle)** advertises a tiny 16-bit Service UUID (`0xAF01`)
 *   with a 4-byte SHA-256 PIN tag + 2-byte session nonce (fits in legacy 31-byte
 *   BLE PDUs on every Android 10+ phone, zero plaintext credentials in broadcast)
 *   and serves the AES-256-GCM encrypted offer JSON over a single GATT read
 *   characteristic.
 *
 * - **Main Phone (Pocket Phone)** arms an OS-offloaded `PendingIntent` BLE scan
 *   filtered strictly by `0xAF01` + the 4-byte PIN tag. Even if AutoForge was
 *   closed, the phone just rebooted, or classic Bluetooth is busy with the car's
 *   hands-free audio, Android wakes AutoForge the instant the user gets in the
 *   car, reads & decrypts the GATT offer, and joins the Spare Phone's Wi-Fi!
 */
@SuppressLint("MissingPermission")
object BleAutoPilot {

    val BLE_ADV_SERVICE_UUID: ParcelUuid = ParcelUuid.fromString("0000af01-0000-1000-8000-00805f9b34fb")
    val BLE_GATT_SERVICE_UUID: UUID = UUID.fromString("6f4a8b10-5c2d-4a9e-9b7e-0a1b2c3d4e50")
    val BLE_GATT_OFFER_CHAR_UUID: UUID = UUID.fromString("6f4a8b10-5c2d-4a9e-9b7e-0a1b2c3d4e51")

    private const val OFFER_TYPE = "AF_AP_OFFER"
    private const val BEACON_COOLDOWN_MS = 12_000L
    private const val BG_SCAN_REQ_CODE = 0xAF01

    private val rng = SecureRandom()

    // ---- Dongle (Spare Phone) state ----
    private val beaconRunning = AtomicBoolean(false)
    @Volatile private var advertiser: BluetoothLeAdvertiser? = null
    @Volatile private var advertiseCallback: AdvertiseCallback? = null
    @Volatile private var gattServer: BluetoothGattServer? = null
    @Volatile private var encryptedOfferBlob: ByteArray = ByteArray(0)

    // ---- Pocket (Main Phone) state ----
    private val activeScanning = AtomicBoolean(false)
    @Volatile private var activeScanner: BluetoothLeScanner? = null
    @Volatile private var activeScanCallback: ScanCallback? = null
    private val gattBusy = AtomicBoolean(false)
    private val gattHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var gattTimeoutRunnable: Runnable? = null
    private val recentBeacons = ConcurrentHashMap<String, Long>()

    fun isBeaconRunning(): Boolean = beaconRunning.get()

    fun isActiveScanning(): Boolean = activeScanning.get()

    fun hasBleAdvertisePermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    fun hasBleScanPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    fun isBleSupported(context: Context): Boolean {
        val bm = context.getSystemService(BluetoothManager::class.java) ?: return false
        val adapter = bm.adapter ?: return false
        return adapter.isEnabled && (adapter.bluetoothLeScanner != null || adapter.bluetoothLeAdvertiser != null)
    }

    // =========================================================================
    // SPARE PHONE (CAR DONGLE) — BLE BEACON + ENCRYPTED GATT SERVER
    // =========================================================================

    fun startBeacon(
        context: Context,
        ssid: String,
        pass: String,
        ips: List<String>,
        port: Int,
        pin: String,
    ) {
        val app = context.applicationContext
        if (!AppSettings.autoPilotBleEnabled(app)) return
        val log = DiagnosticLogger(app, "autopilot-ble")
        if (!hasBleAdvertisePermission(app)) {
            log.log("BLE advertise permission missing -- Classic BT offer still active")
            return
        }
        val bm = app.getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bm.adapter ?: return
        if (!adapter.isEnabled) return
        val adv = adapter.bluetoothLeAdvertiser
        if (adv == null) {
            log.log("BluetoothLeAdvertiser unavailable on this device")
            return
        }

        val pinHash = NativeBridge.relayPinDigestHex(pin)
        val tag = BleOfferCrypto.pinTag(pinHash) ?: return
        val offerJson = JSONObject().apply {
            put("type", OFFER_TYPE)
            put("ssid", ssid)
            put("pass", pass)
            put("ip", ips.firstOrNull().orEmpty())
            put("ips", JSONArray(ips))
            put("port", port)
        }.toString()
        val encrypted = BleOfferCrypto.encryptOffer(offerJson, pinHash)
        if (encrypted == null) {
            log.log("failed to encrypt BLE offer payload")
            return
        }
        encryptedOfferBlob = encrypted

        if (beaconRunning.get()) {
            // Already advertising — payload updated in place!
            return
        }

        // Open GATT server hosting the encrypted offer characteristic (supports long reads).
        val server = runCatching {
            bm.openGattServer(app, object : BluetoothGattServerCallback() {
                override fun onCharacteristicReadRequest(
                    device: BluetoothDevice,
                    requestId: Int,
                    offset: Int,
                    characteristic: BluetoothGattCharacteristic,
                ) {
                    if (characteristic.uuid != BLE_GATT_OFFER_CHAR_UUID) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                        return
                    }
                    val blob = encryptedOfferBlob
                    if (offset >= blob.size) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, ByteArray(0))
                    } else {
                        val slice = blob.copyOfRange(offset, blob.size)
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                    }
                }
            })
        }.getOrNull()
        if (server == null) {
            log.log("openGattServer returned null")
            return
        }
        val service = BluetoothGattService(BLE_GATT_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val ch = BluetoothGattCharacteristic(
            BLE_GATT_OFFER_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        service.addCharacteristic(ch)
        if (!runCatching { server.addService(service) }.getOrDefault(false)) {
            runCatching { server.close() }
            log.log("failed to add BLE GATT offer service")
            return
        }
        gattServer = server

        // 4-byte PIN tag + 2-byte random session nonce = 6 bytes Service Data (fits legacy 31B PDU).
        val nonce = ByteArray(2).also { rng.nextBytes(it) }
        val serviceData = ByteArray(6).also {
            System.arraycopy(tag, 0, it, 0, 4)
            System.arraycopy(nonce, 0, it, 4, 2)
        }
        val advSettings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(BLE_ADV_SERVICE_UUID)
            .addServiceData(BLE_ADV_SERVICE_UUID, serviceData)
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                beaconRunning.set(true)
                log.log("BLE Auto-Pilot beacon advertising (zero-pairing handoff ready, ${encrypted.size}B encrypted offer)")
                RelayStateHolder.update { it.copy(bleBeaconActive = true) }
            }

            override fun onStartFailure(errorCode: Int) {
                beaconRunning.set(false)
                log.log("BLE advertise failed errorCode=$errorCode (Classic BT offer still active)")
                RelayStateHolder.update { it.copy(bleBeaconActive = false) }
            }
        }
        advertiser = adv
        advertiseCallback = cb
        runCatching { adv.startAdvertising(advSettings, advData, cb) }
            .onFailure {
                log.log("startAdvertising threw: ${it.message}")
                stopBeacon(app)
            }
    }

    fun updateBeaconIps(context: Context, ssid: String, pass: String, ips: List<String>, port: Int, pin: String) {
        if (!beaconRunning.get()) {
            startBeacon(context, ssid, pass, ips, port, pin)
            return
        }
        val pinHash = NativeBridge.relayPinDigestHex(pin)
        val offerJson = JSONObject().apply {
            put("type", OFFER_TYPE)
            put("ssid", ssid)
            put("pass", pass)
            put("ip", ips.firstOrNull().orEmpty())
            put("ips", JSONArray(ips))
            put("port", port)
        }.toString()
        BleOfferCrypto.encryptOffer(offerJson, pinHash)?.let { encryptedOfferBlob = it }
    }

    fun stopBeacon(context: Context) {
        beaconRunning.set(false)
        advertiseCallback?.let { cb ->
            runCatching { advertiser?.stopAdvertising(cb) }
        }
        advertiseCallback = null
        advertiser = null
        runCatching { gattServer?.close() }
        gattServer = null
        encryptedOfferBlob = ByteArray(0)
        RelayStateHolder.update { it.copy(bleBeaconActive = false) }
    }

    // =========================================================================
    // MAIN PHONE (POCKET PHONE) — OS BACKGROUND SCAN + ACTIVE SCAN + GATT READ
    // =========================================================================

    private fun backgroundScanPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, BleAutoPilotReceiver::class.java)
            .setAction(BleAutoPilotReceiver.ACTION_BLE_BEACON_FOUND)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, BG_SCAN_REQ_CODE, intent, flags)
    }

    private fun buildPinScanFilters(context: Context): List<ScanFilter> {
        val pinHash = NativeBridge.relayPinDigestHex(AppSettings.relayPin(context))
        val tag = BleOfferCrypto.pinTag(pinHash)
        val builder = ScanFilter.Builder().setServiceUuid(BLE_ADV_SERVICE_UUID)
        if (tag != null) {
            // Hardware-offloaded match on the first 4 bytes (PIN tag); mask bytes 4..5 (random nonce) as 0.
            val data = ByteArray(6).also { System.arraycopy(tag, 0, it, 0, 4) }
            val mask = byteArrayOf(
                0xFF.toByte(),
                0xFF.toByte(),
                0xFF.toByte(),
                0xFF.toByte(),
                0x00,
                0x00,
            )
            builder.setServiceData(BLE_ADV_SERVICE_UUID, data, mask)
        }
        return listOf(builder.build())
    }

    /**
     * Registers an OS-managed, hardware-filtered BLE scan so Android automatically wakes
     * AutoForge when the user steps into the car — even if the app was swiped away or rebooted.
     */
    fun armBackgroundBleScan(context: Context): Boolean {
        val app = context.applicationContext
        if (!AppSettings.isMainPhoneWirelessReady(app)) {
            disarmBackgroundBleScan(app)
            return false
        }
        val log = DiagnosticLogger(app, "autopilot-ble")
        if (!hasBleScanPermission(app)) {
            log.log("cannot arm background BLE scan: BLUETOOTH_SCAN/CONNECT missing")
            return false
        }
        val scanner = app.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: return false
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        val pi = backgroundScanPendingIntent(app)
        return runCatching {
            scanner.stopScan(pi)
            val rc = scanner.startScan(buildPinScanFilters(app), settings, pi)
            log.log("OS background BLE Auto-Pilot scan armed rc=$rc")
            rc == 0
        }.getOrElse {
            log.log("armBackgroundBleScan failed: ${it.message}")
            false
        }
    }

    fun disarmBackgroundBleScan(context: Context) {
        val app = context.applicationContext
        if (!hasBleScanPermission(app)) return
        val scanner = app.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner ?: return
        runCatching { scanner.stopScan(backgroundScanPendingIntent(app)) }
    }

    /** Faster in-process BLE scan while Pocket Relay is actively running. */
    fun startActiveBleScan(context: Context) {
        val app = context.applicationContext
        if (!AppSettings.autoPilotBleEnabled(app)) return
        if (!hasBleScanPermission(app)) return
        if (!activeScanning.compareAndSet(false, true)) return
        val log = DiagnosticLogger(app, "autopilot-ble")
        val scanner = app.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            activeScanning.set(false)
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(app, result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { handleScanResult(app, it) }
            }

            override fun onScanFailed(errorCode: Int) {
                log.log("active BLE scan failed errorCode=$errorCode")
                activeScanning.set(false)
            }
        }
        activeScanner = scanner
        activeScanCallback = cb
        runCatching {
            scanner.startScan(buildPinScanFilters(app), settings, cb)
            log.log("active BLE Auto-Pilot scanner started")
            RelayStateHolder.update { it.copy(bleBeaconActive = true) }
        }.onFailure {
            activeScanning.set(false)
            log.log("startActiveBleScan failed: ${it.message}")
        }
    }

    fun stopActiveBleScan(context: Context) {
        if (!activeScanning.compareAndSet(true, false)) return
        activeScanCallback?.let { cb ->
            runCatching { activeScanner?.stopScan(cb) }
        }
        activeScanCallback = null
        activeScanner = null
        RelayStateHolder.update { it.copy(bleBeaconActive = false) }
    }

    fun handleScanResult(context: Context, result: ScanResult) {
        val app = context.applicationContext
        if (!AppSettings.isMainPhoneWirelessReady(app)) return
        if (dev.caraalink.connection.ConnectionStateHolder.snapshot.link == dev.caraalink.connection.CarLink.CABLE) return
        if (RelayStateHolder.state.clientConnected) return

        val serviceData = result.scanRecord?.getServiceData(BLE_ADV_SERVICE_UUID) ?: return
        val localPin = AppSettings.relayPin(app)
        val localPinHash = NativeBridge.relayPinDigestHex(localPin)
        if (!BleOfferCrypto.matchesPinTag(serviceData, localPinHash)) return

        val addr = result.device?.address ?: return
        val nonceHex = if (serviceData.size >= 6) {
            "%02x%02x".format(serviceData[4].toInt() and 0xFF, serviceData[5].toInt() and 0xFF)
        } else {
            "0000"
        }
        val key = "$addr:$nonceHex"
        val now = SystemClock.elapsedRealtime()
        val prev = recentBeacons[key] ?: 0L
        if (now - prev < BEACON_COOLDOWN_MS) return
        recentBeacons[key] = now

        if (!gattBusy.compareAndSet(false, true)) return
        val log = DiagnosticLogger(app, "autopilot-ble")
        log.log("matched Spare Phone BLE beacon addr=$addr nonce=$nonceHex rssi=${result.rssi} — reading encrypted GATT offer")

        fetchEncryptedOfferViaGatt(app, log, result.device, localPin, localPinHash)
    }

    private fun fetchEncryptedOfferViaGatt(
        app: Context,
        log: DiagnosticLogger,
        device: BluetoothDevice,
        localPin: String,
        localPinHash: String,
    ) {
        val releaseGatt: (BluetoothGatt?) -> Unit = { g ->
            gattTimeoutRunnable?.let { gattHandler.removeCallbacks(it) }
            gattTimeoutRunnable = null
            runCatching { g?.disconnect() }
            runCatching { g?.close() }
            gattBusy.set(false)
        }
        var activeGatt: BluetoothGatt? = null
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!runCatching { gatt.requestMtu(512) }.getOrDefault(false)) {
                        gatt.discoverServices()
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    releaseGatt(gatt)
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    releaseGatt(gatt)
                    return
                }
                val ch = gatt.getService(BLE_GATT_SERVICE_UUID)?.getCharacteristic(BLE_GATT_OFFER_CHAR_UUID)
                if (ch == null) {
                    log.log("BLE GATT offer characteristic not found on ${device.address}")
                    releaseGatt(gatt)
                    return
                }
                if (!runCatching { gatt.readCharacteristic(ch) }.getOrDefault(false)) {
                    releaseGatt(gatt)
                }
            }

            @Deprecated("Deprecated in API 33")
            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    handleOfferBytes(gatt, status, characteristic.value)
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                handleOfferBytes(gatt, status, value)
            }

            private fun handleOfferBytes(gatt: BluetoothGatt, status: Int, bytes: ByteArray?) {
                releaseGatt(gatt)
                if (status != BluetoothGatt.GATT_SUCCESS || bytes == null || bytes.isEmpty()) {
                    log.log("BLE GATT offer read failed status=$status")
                    return
                }
                val jsonText = BleOfferCrypto.decryptOffer(bytes, localPinHash)
                if (jsonText == null) {
                    log.log("BLE GATT offer AES-256-GCM auth failed (wrong PIN or tampered)")
                    RelayStateHolder.update { it.copy(lastError = "Auto-Pilot PIN mismatch from BLE Spare Phone") }
                    return
                }
                runCatching {
                    val obj = JSONObject(jsonText)
                    if (obj.optString("type") != OFFER_TYPE) return
                    val ssid = obj.optString("ssid").trim()
                    val pass = obj.optString("pass")
                    val ips = LinkedHashSet<String>()
                    obj.optString("ip").trim().takeIf { it.isNotBlank() }?.let { ips.add(it) }
                    obj.optJSONArray("ips")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { ips.add(it) }
                        }
                    }
                    val port = obj.optInt("port", 18529)
                    if (ssid.isBlank() || pass.isBlank() || ips.isEmpty() || port <= 0) return
                    log.log("BLE Auto-Pilot verified offer ssid=$ssid ips=$ips port=$port")
                    AutoPilotWireless.acceptVerifiedOffer(app, log, ssid, pass, ips.toList(), port, localPin, via = "BLE")
                }.onFailure {
                    log.log("BLE offer JSON parse error: ${it.message}")
                }
            }
        }
        val gatt = runCatching {
            device.connectGatt(app, false, cb, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        activeGatt = gatt
        if (gatt == null) {
            gattBusy.set(false)
        } else {
            val timeout = Runnable {
                log.log("BLE GATT handoff timed out after 6s -- releasing lock")
                releaseGatt(activeGatt)
            }
            gattTimeoutRunnable = timeout
            gattHandler.postDelayed(timeout, 6_000L)
        }
    }
}
