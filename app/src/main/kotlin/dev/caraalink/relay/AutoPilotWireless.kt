package dev.caraalink.relay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.nativebridge.ReverseBridgeCallback
import dev.caraalink.settings.AppSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Auto-Pilot Spare-Phone Wireless Bridge (Zero root, Zero dongle cost).
 *
 * - **Spare Phone (Car Dongle)** starts Android's built-in `LocalOnlyHotspot`
 *   (falling back to `WifiP2pManager.createGroup`), opens the Rust
 *   `ReverseRelayBridge` on TCP `18529`, and hands its SSID/WPA2/candidate IPs
 *   + SHA-256 PIN digest over Bluetooth RFCOMM to the paired Main Phone.
 *   Optionally dims the spare phone screen in Kiosk mode and restores brightness
 *   on unplug.
 *
 * - **Main Phone (Pocket Phone)** listens on the matching Bluetooth RFCOMM
 *   UUID (insecure RFCOMM — authenticated by 256-bit SHA-256 PIN digest),
 *   silently warms up Android Auto via Shizuku, joins the Spare Phone's local
 *   Wi-Fi via Shizuku `cmd wifi` (zero popup even when screen is off!) or
 *   `WifiNetworkSpecifier` (keeping 5G/4G cellular data 100% active!), and
 *   maintains a self-healing lazy-open reverse AA tunnel.
 */
@SuppressLint("MissingPermission")
object AutoPilotWireless {

    val AUTOPILOT_BT_UUID: UUID = UUID.fromString("6f4a8b10-5c2d-4a9e-9b7e-0a1b2c3d4e5f")
    private const val REVERSE_PORT = 18529
    private const val OFFER_TYPE = "AF_AP_OFFER"
    private const val ACK_TYPE = "AF_AP_ACK"

    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- Dongle (Spare Phone) state ----
    private val dongleActive = AtomicBoolean(false)
    @Volatile private var reverseBridgeHandle: Long = 0L
    @Volatile private var reverseLocalAaPort: Int = 0
    @Volatile private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var p2pChannel: WifiP2pManager.Channel? = null
    @Volatile private var p2pManager: WifiP2pManager? = null
    @Volatile private var savedBrightness: Int? = null
    @Volatile private var offerThread: Thread? = null
    @Volatile private var dongleWifiLock: WifiManager.WifiLock? = null

    // ---- Pocket (Main Phone) state ----
    private val pocketActive = AtomicBoolean(false)
    @Volatile private var btServerSocket: BluetoothServerSocket? = null
    @Volatile private var pocketAcceptThread: Thread? = null
    @Volatile private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var activeClientThread: Thread? = null
    @Volatile private var pocketWifiLock: WifiManager.WifiLock? = null
    @Volatile private var activeOfferKey: String? = null
    @Volatile private var activeOfferAtMs: Long = 0L
    private val pocketShizukuToken = Any()

    fun dongleLocalAaPort(): Int =
        if (dongleActive.get() && reverseBridgeHandle != 0L &&
            NativeBridge.relayReverseBridgeIsConnected(reverseBridgeHandle)
        ) {
            reverseLocalAaPort
        } else {
            0
        }

    fun isDongleActive(): Boolean = dongleActive.get()

    fun isPocketActive(): Boolean = pocketActive.get()

    // =========================================================================
    // SPARE PHONE (CAR DONGLE) SIDE
    // =========================================================================

    fun startDongleAutoPilot(context: Context) {
        if (!AppSettings.autoPilotEnabled(context)) return
        if (!dongleActive.compareAndSet(false, true)) return
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "autopilot-dongle")
        log.log("starting Auto-Pilot Car Dongle mode")

        val pin = AppSettings.relayPin(app)
        val handle = NativeBridge.relayReverseBridgeStart(
            pin,
            object : ReverseBridgeCallback {
                override fun onLog(line: String) = log.log(line)

                override fun onMainPhoneConnected(peer: String, localAaPort: Int) {
                    reverseLocalAaPort = localAaPort
                    // Silence 2.4 GHz BLE beacon immediately once connected so 100% of Wi-Fi airtime goes to AA video!
                    BleAutoPilot.stopBeacon(app)
                    RelayStateHolder.update {
                        it.copy(
                            autoPilotActive = true,
                            clientConnected = true,
                            connectedPeer = "Auto-Pilot ($peer)",
                            autoPilotStatus = "Main phone connected ($peer)",
                            lastError = null,
                        )
                    }
                    if (AppSettings.dongleKioskDim(app)) {
                        dimSparePhone(app, log)
                    }
                }

                override fun onMainPhoneDisconnected(peer: String) {
                    RelayStateHolder.update {
                        it.copy(
                            clientConnected = false,
                            connectedPeer = null,
                            autoPilotStatus = "Waiting for Main phone…",
                        )
                    }
                }

                override fun onBadPin(peer: String) {
                    RelayStateHolder.update {
                        it.copy(lastError = "Wrong Auto-Pilot pairing code from $peer")
                    }
                }
            },
        )
        if (handle == 0L) {
            dongleActive.set(false)
            log.log("failed to start ReverseRelayBridge on port $REVERSE_PORT")
            RelayStateHolder.update {
                it.copy(autoPilotActive = false, lastError = "Could not open Auto-Pilot port $REVERSE_PORT")
            }
            return
        }
        reverseBridgeHandle = handle
        reverseLocalAaPort = NativeBridge.relayReverseBridgeLocalPort(handle)
        RelayStateHolder.update {
            it.copy(autoPilotActive = true, autoPilotStatus = "Starting local hotspot…", lastError = null)
        }

        if (HeadUnitAutoStart.isShizukuReady()) {
            Thread({ HeadUnitAutoStart.ensureRadiosViaShizuku(app) }, "AP-radios").start()
        }

        dongleWifiLock = acquireLowLatencyWifiLock(app, "autoforge:dongle-ap")
        startLocalHotspotOrP2p(app, log, pin)
    }

    /**
     * Called when the Spare Phone connects over Classic Hotspot Relay (e.g., Main Phone's
     * mobile hotspot). Tears down competing LocalOnlyHotspot, BLE beacon, and Classic BT
     * RFCOMM retries so 100% of a 2.4 GHz single-antenna chip goes to Android Auto video,
     * while keeping a low-latency Wi-Fi lock active for the duration of the drive.
     */
    fun pauseForClassicRelay(context: Context) {
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "autopilot-dongle")
        if (dongleWifiLock?.isHeld != true) {
            dongleWifiLock = acquireLowLatencyWifiLock(app, "autoforge:dongle-relay")
        }
        if (!dongleActive.compareAndSet(true, false)) {
            BleAutoPilot.stopBeacon(app)
            return
        }
        log.log("Classic Hotspot Relay active -- pausing LocalOnlyHotspot, BLE beacon, Wireless AA RFCOMM, and BT retries to eliminate 2.4 GHz interference")
        WirelessAaRfcommResponder.stop()
        BleAutoPilot.stopBeacon(app)
        offerThread?.interrupt()
        offerThread = null

        hotspotReservation?.let { runCatching { it.close() } }
        hotspotReservation = null

        val pm = p2pManager
        val ch = p2pChannel
        if (pm != null && ch != null) {
            runCatching { pm.removeGroup(ch, null) }
        }
        p2pManager = null
        p2pChannel = null

        val h = reverseBridgeHandle
        reverseBridgeHandle = 0L
        reverseLocalAaPort = 0
        if (h != 0L) {
            NativeBridge.relayReverseBridgeDestroy(h)
        }
        RelayStateHolder.update {
            it.copy(
                autoPilotActive = false,
                bleBeaconActive = false,
                autoPilotStatus = "Streaming via Hotspot Relay (zero BT/BLE interference)",
            )
        }
    }

    fun stopDongleAutoPilot(context: Context) {
        val app = context.applicationContext
        if (!dongleActive.compareAndSet(true, false)) {
            releaseWifiLock(dongleWifiLock)
            dongleWifiLock = null
            BleAutoPilot.stopBeacon(app)
            return
        }
        val log = DiagnosticLogger(app, "autopilot-dongle")
        log.log("stopping Auto-Pilot Car Dongle mode")

        WirelessAaRfcommResponder.stop()
        BleAutoPilot.stopBeacon(app)
        offerThread?.interrupt()
        offerThread = null

        hotspotReservation?.let { runCatching { it.close() } }
        hotspotReservation = null

        val pm = p2pManager
        val ch = p2pChannel
        if (pm != null && ch != null) {
            runCatching { pm.removeGroup(ch, null) }
        }
        p2pManager = null
        p2pChannel = null

        releaseWifiLock(dongleWifiLock)
        dongleWifiLock = null

        val h = reverseBridgeHandle
        reverseBridgeHandle = 0L
        reverseLocalAaPort = 0
        if (h != 0L) {
            NativeBridge.relayReverseBridgeDestroy(h)
        }
        restoreSpareBrightness(app, log)

        RelayStateHolder.update {
            it.copy(
                autoPilotActive = false,
                clientConnected = false,
                connectedPeer = null,
                autoPilotStatus = null,
                bleBeaconActive = false,
                wifiBandInfo = null,
            )
        }
    }

    private fun startLocalHotspotOrP2p(app: Context, log: DiagnosticLogger, pin: String) {
        if (!hasHotspotPermission(app)) {
            log.log("missing Wi-Fi/location permission for LocalOnlyHotspot -- trying Wi-Fi Direct group")
            startP2pFallback(app, log, pin)
            return
        }
        val wm = app.applicationContext.getSystemService(WifiManager::class.java)
        if (wm == null) {
            startP2pFallback(app, log, pin)
            return
        }
        val started = runCatching {
            wm.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        if (!dongleActive.get()) {
                            runCatching { reservation.close() }
                            return
                        }
                        hotspotReservation = reservation
                        val (ssid, pass) = extractHotspotCredentials(reservation)
                        if (ssid.isNullOrBlank() || pass.isNullOrBlank()) {
                            log.log("LocalOnlyHotspot started without readable credentials -- falling back to P2P")
                            runCatching { reservation.close() }
                            hotspotReservation = null
                            startP2pFallback(app, log, pin)
                            return
                        }
                        val bandLabel = detectHotspotBandLabel(app, reservation)
                        log.log("LocalOnlyHotspot up ssid=$ssid band=$bandLabel")
                        RelayStateHolder.update {
                            it.copy(
                                autoPilotStatus = "Hotspot ready ($ssid) · Reaching Main phone…",
                                wifiBandInfo = bandLabel,
                            )
                        }
                        startOfferLoop(app, log, ssid, pass, pin)
                    }

                    override fun onFailed(reason: Int) {
                        log.log("LocalOnlyHotspot failed reason=$reason -- trying Wi-Fi Direct group")
                        if (dongleActive.get()) startP2pFallback(app, log, pin)
                    }

                    override fun onStopped() {
                        log.log("LocalOnlyHotspot stopped")
                        hotspotReservation = null
                    }
                },
                mainHandler,
            )
        }.isSuccess
        if (!started) {
            startP2pFallback(app, log, pin)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractHotspotCredentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String?, String?> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cfg = res.softApConfiguration
            val ssid = cfg.ssid
            val pass = cfg.passphrase
            ssid to pass
        } else {
            val cfg = res.wifiConfiguration
            cfg?.SSID to cfg?.preSharedKey
        }
    }

    private fun detectHotspotBandLabel(app: Context, res: WifiManager.LocalOnlyHotspotReservation): String {
        val text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { res.softApConfiguration.toString() }.getOrDefault("")
        } else {
            ""
        }
        return when {
            text.contains("5GHZ", ignoreCase = true) || text.contains("5 GHz", ignoreCase = true) -> "5 GHz"
            RelayManager.is5GHzSupported(app) -> "Auto (5 GHz ready)"
            else -> "2.4 GHz"
        }
    }

    private fun startP2pFallback(app: Context, log: DiagnosticLogger, pin: String) {
        if (!hasHotspotPermission(app)) {
            RelayStateHolder.update {
                it.copy(autoPilotStatus = "Grant Nearby Wi-Fi / Location permission for Auto-Pilot")
            }
            return
        }
        val pm = app.getSystemService(WifiP2pManager::class.java) ?: return
        val ch = pm.initialize(app, mainHandler.looper, null) ?: return
        p2pManager = pm
        p2pChannel = ch

        val bandPref = AppSettings.autoPilotWifiBand(app)
        val want5Ghz = bandPref != AppSettings.WifiBandPref.BAND_2GHZ && RelayManager.is5GHzSupported(app)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val chosenBand = if (want5Ghz) WifiP2pConfig.GROUP_OWNER_BAND_5GHZ else WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
            val bandLabel = if (want5Ghz) "5 GHz (Wi-Fi Direct)" else "2.4 GHz (Wi-Fi Direct)"
            val suffix = (1000..9999).random()
            val pass = "AF${(100000..999999).random()}"
            val cfg = runCatching {
                WifiP2pConfig.Builder()
                    .setNetworkName("DIRECT-AF-$suffix")
                    .setPassphrase(pass)
                    .setGroupOperatingBand(chosenBand)
                    .build()
            }.getOrNull()
            if (cfg != null) {
                runCatching {
                    pm.createGroup(ch, cfg, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            onP2pGroupCreated(app, log, pm, ch, pin, bandLabel)
                        }

                        override fun onFailure(reason: Int) {
                            log.log("Wi-Fi Direct $bandLabel createGroup failed reason=$reason -- trying default band")
                            if (dongleActive.get()) {
                                createDefaultP2pGroup(app, log, pm, ch, pin)
                            }
                        }
                    })
                }.onSuccess { return }
            }
        }
        createDefaultP2pGroup(app, log, pm, ch, pin)
    }

    private fun createDefaultP2pGroup(
        app: Context,
        log: DiagnosticLogger,
        pm: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        pin: String,
    ) {
        runCatching {
            pm.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    onP2pGroupCreated(app, log, pm, ch, pin, "2.4 GHz (Wi-Fi Direct)")
                }

                override fun onFailure(reason: Int) {
                    log.log("Wi-Fi Direct createGroup failed reason=$reason")
                    RelayStateHolder.update {
                        it.copy(autoPilotStatus = "Hotspot unavailable (err $reason) — use Classic Hotspot Relay")
                    }
                }
            })
        }
    }

    private fun onP2pGroupCreated(
        app: Context,
        log: DiagnosticLogger,
        pm: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        pin: String,
        bandLabel: String,
    ) {
        mainHandler.postDelayed({
            if (!dongleActive.get()) return@postDelayed
            runCatching {
                pm.requestGroupInfo(ch) { group ->
                    val ssid = group?.networkName
                    val pass = group?.passphrase
                    val freq = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) group?.frequency ?: 0 else 0
                    val actualBand = when {
                        freq >= 4900 -> "5 GHz ($freq MHz)"
                        freq > 0 -> "2.4 GHz ($freq MHz)"
                        else -> bandLabel
                    }
                    if (!ssid.isNullOrBlank() && !pass.isNullOrBlank() && dongleActive.get()) {
                        log.log("Wi-Fi Direct GO ready ssid=$ssid band=$actualBand")
                        RelayStateHolder.update {
                            it.copy(
                                autoPilotStatus = "Wi-Fi Direct ready ($ssid) · Reaching Main phone…",
                                wifiBandInfo = actualBand,
                            )
                        }
                        startOfferLoop(app, log, ssid, pass, pin)
                    }
                }
            }
        }, 800L)
    }

    private fun startOfferLoop(app: Context, log: DiagnosticLogger, ssid: String, pass: String, pin: String) {
        offerThread?.interrupt()
        val t = Thread({
            val pinHash = NativeBridge.relayPinDigestHex(pin)
            var warnedMissingAddr = false
            var lastBeaconIps: List<String> = emptyList()
            while (dongleActive.get() && !Thread.currentThread().isInterrupted) {
                if (reverseBridgeHandle != 0L && NativeBridge.relayReverseBridgeIsConnected(reverseBridgeHandle)) {
                    try {
                        Thread.sleep(2_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                val ips = detectLocalApIps()
                if (ips.isNotEmpty() && (!BleAutoPilot.isBeaconRunning() || ips != lastBeaconIps)) {
                    lastBeaconIps = ips
                    // Advertise AES-256-GCM BLE beacon only while waiting for Main Phone (silenced once connected!).
                    BleAutoPilot.updateBeaconIps(app, ssid, pass, ips, REVERSE_PORT, pin)
                    // Also expose standard Wireless Android Auto RFCOMM responder (UUID 4de17a00-...)
                    // + TCP 5288 acceptor so ANY Android phone / BetterAuto connects natively!
                    val is5g = RelayStateHolder.state.wifiBandInfo?.contains("5 GHz", ignoreCase = true) == true
                    val bssidHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        runCatching {
                            val cfg = hotspotReservation?.softApConfiguration
                            cfg?.javaClass?.getMethod("getBssid")?.invoke(cfg)?.toString()
                        }.getOrNull()
                    } else null
                    WirelessAaRfcommResponder.startOrUpdate(
                        context = app,
                        ssid = ssid,
                        password = pass,
                        ipAddress = ips.first(),
                        is5Ghz = is5g,
                        bssidHint = bssidHint,
                    )
                }
                // Re-read dynamically every cycle so picking Main Phone in UI takes effect immediately.
                val mainAddr = AppSettings.donglePairedMainAddress(app)
                if (mainAddr.isNullOrBlank()) {
                    if (!warnedMissingAddr) {
                        warnedMissingAddr = true
                        log.log("no paired Main Phone selected — relying on BLE Auto-Pilot beacon")
                        RelayStateHolder.update {
                            it.copy(
                                autoPilotStatus = if (BleAutoPilot.isBeaconRunning()) {
                                    "BLE Beacon + Hotspot ready ($ssid) · Waiting for Main Phone…"
                                } else {
                                    "Hotspot ready ($ssid) · Pair Main Phone or enable BLE Beacon"
                                },
                            )
                        }
                    }
                    try {
                        Thread.sleep(2_500L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                warnedMissingAddr = false
                if (ips.isNotEmpty()) {
                    sendOfferOverBt(app, log, mainAddr, ssid, pass, ips, pinHash)
                } else {
                    log.log("waiting for local AP IPv4 interface…")
                }
                try {
                    Thread.sleep(3_500L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "AutoPilot-offer").also { it.isDaemon = true }
        offerThread = t
        t.start()
    }

    private fun sendOfferOverBt(
        app: Context,
        log: DiagnosticLogger,
        mainAddr: String,
        ssid: String,
        pass: String,
        ips: List<String>,
        pinHash: String,
    ) {
        if (!hasBtConnectPermission(app)) {
            log.log("BLUETOOTH_CONNECT missing on dongle")
            RelayStateHolder.update {
                it.copy(autoPilotStatus = "Grant Bluetooth permission on this Spare Phone")
            }
            return
        }
        val bm = app.getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bm.adapter ?: return
        val device = runCatching { adapter.getRemoteDevice(mainAddr) }.getOrNull() ?: return

        // Try insecure RFCOMM first (matches Main Phone listener and avoids background MITM prompts;
        // authentication is enforced via 256-bit SHA-256 PIN digest), then fall back to secure RFCOMM.
        val attempts = listOf(
            "insecure" to { device.createInsecureRfcommSocketToServiceRecord(AUTOPILOT_BT_UUID) },
            "secure" to { device.createRfcommSocketToServiceRecord(AUTOPILOT_BT_UUID) },
        )
        var lastErr: String? = null
        for ((kind, factory) in attempts) {
            if (!dongleActive.get()) return
            var sock: BluetoothSocket? = null
            try {
                sock = factory()
                sock.connect()
                val offer = JSONObject().apply {
                    put("type", OFFER_TYPE)
                    put("ssid", ssid)
                    put("pass", pass)
                    put("ip", ips.first())
                    put("ips", JSONArray(ips))
                    put("port", REVERSE_PORT)
                    put("pinHash", pinHash)
                }.toString() + "\n"
                sock.outputStream.write(offer.toByteArray(Charsets.UTF_8))
                sock.outputStream.flush()
                val ack = BufferedReader(InputStreamReader(sock.inputStream)).readLine()
                log.log("BT offer ($kind) sent to $mainAddr ips=$ips ack=${ack?.take(80)}")
                RelayStateHolder.update {
                    it.copy(autoPilotStatus = "Offer sent to Main Phone · Waiting for Wi-Fi tunnel…")
                }
                return
            } catch (e: Exception) {
                lastErr = e.message
                log.log("BT offer ($kind) to $mainAddr failed: ${e.message}")
            } finally {
                runCatching { sock?.close() }
            }
        }
        RelayStateHolder.update {
            it.copy(autoPilotStatus = "Waiting for Main Phone (start Pocket Relay & pair BT: ${lastErr?.take(40) ?: "offline"})")
        }
    }

    /**
     * Strictly prioritizes hotspot / SoftAP / Wi-Fi Direct interfaces (`swlan*`, `ap*`, `p2p*`)
     * ahead of client `wlan0` so home Wi-Fi never shadows the LocalOnlyHotspot IP.
     */
    private fun detectLocalApIps(): List<String> {
        val softAp = LinkedHashSet<String>()
        val wlan = LinkedHashSet<String>()
        val other = LinkedHashSet<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        when {
                            name.startsWith("swlan") || name.startsWith("ap") ||
                                name.startsWith("p2p") || name.startsWith("wlan1") ||
                                name.startsWith("wlan2") -> softAp.add(ip)
                            name.startsWith("wlan") -> wlan.add(ip)
                            else -> other.add(ip)
                        }
                    }
                }
            }
        }
        return (softAp + wlan + other).toList()
    }

    private fun dimSparePhone(app: Context, log: DiagnosticLogger) {
        if (!HeadUnitAutoStart.isShizukuReady()) return
        if (savedBrightness == null) {
            savedBrightness = runCatching {
                Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            }.getOrNull()
        }
        val ok = HeadUnitAutoStart.setSpareBrightness(app, 1)
        log.log("Kiosk dim -> ok=$ok (saved=$savedBrightness)")
    }

    private fun restoreSpareBrightness(app: Context, log: DiagnosticLogger) {
        val prev = savedBrightness ?: return
        savedBrightness = null
        if (!HeadUnitAutoStart.isShizukuReady()) return
        val ok = HeadUnitAutoStart.setSpareBrightness(app, prev)
        log.log("Kiosk brightness restored to $prev -> ok=$ok")
    }

    // =========================================================================
    // MAIN PHONE (POCKET PHONE) SIDE
    // =========================================================================

    fun startPocketAutoPilotListener(context: Context) {
        if (!pocketActive.compareAndSet(false, true)) return
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "autopilot-pocket")
        pocketWifiLock = acquireLowLatencyWifiLock(app, "autoforge:pocket-relay")

        // Start zero-BT-pairing BLE Auto-Pilot scanner + arm OS background scan!
        BleAutoPilot.startActiveBleScan(app)
        if (AppSettings.pocketAlwaysReady(app)) {
            BleAutoPilot.armBackgroundBleScan(app)
        }

        if (!hasBtConnectPermission(app)) {
            log.log("BLUETOOTH_CONNECT not granted -- skipping Classic BT RFCOMM listener")
            if (!BleAutoPilot.isActiveScanning()) {
                pocketActive.set(false)
            }
            return
        }
        val bm = app.getSystemService(BluetoothManager::class.java)
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            log.log("Bluetooth unavailable or off -- Auto-Pilot BT listener paused")
            pocketActive.set(false)
            return
        }
        val t = Thread({
            try {
                // Insecure RFCOMM allows seamless background connect from paired Spare Phone;
                // authentication is strictly enforced via constant-time 256-bit SHA-256 PIN digest.
                val server = runCatching {
                    adapter.listenUsingInsecureRfcommWithServiceRecord("AutoForge", AUTOPILOT_BT_UUID)
                }.getOrElse {
                    adapter.listenUsingRfcommWithServiceRecord("AutoForge", AUTOPILOT_BT_UUID)
                }
                btServerSocket = server
                log.log("Auto-Pilot BT RFCOMM + BLE listeners ready")
                RelayStateHolder.update {
                    it.copy(
                        autoPilotActive = true,
                        autoPilotStatus = if (BleAutoPilot.isActiveScanning()) {
                            "Listening for Spare Phone (BLE Beacon + Bluetooth)…"
                        } else {
                            "Listening for Spare Phone (Bluetooth + Hotspot)…"
                        },
                    )
                }
                while (pocketActive.get()) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        if (!pocketActive.get()) break
                        continue
                    }
                    handleIncomingOffer(app, log, sock)
                }
            } catch (e: Exception) {
                if (pocketActive.get()) log.log("Auto-Pilot BT listener error: ${e.message}")
            } finally {
                runCatching { btServerSocket?.close() }
                btServerSocket = null
                pocketActive.set(false)
            }
        }, "AutoPilot-bt-listen").also { it.isDaemon = true }
        pocketAcceptThread = t
        t.start()
    }

    fun stopPocketAutoPilotListener(context: Context) {
        pocketActive.set(false)
        activeOfferKey = null
        activeOfferAtMs = 0L
        NativeBridge.relayReverseClientStop()
        BleAutoPilot.stopActiveBleScan(context.applicationContext)
        runCatching { btServerSocket?.close() }
        btServerSocket = null
        pocketAcceptThread?.interrupt()
        pocketAcceptThread = null
        activeClientThread?.interrupt()
        activeClientThread = null
        releaseWifiRequest(context.applicationContext)
        releaseWifiLock(pocketWifiLock)
        pocketWifiLock = null
        RelayStateHolder.update {
            it.copy(autoPilotActive = false, autoPilotStatus = null, bleBeaconActive = false, wifiBandInfo = null)
        }
    }

    /**
     * Shared entry point for BOTH Classic BT RFCOMM and encrypted BLE GATT offers.
     * Deduplicates concurrent arrivals for the same `(ssid, port)` so dual-path
     * discovery never churns an active tunnel.
     */
    @Synchronized
    fun acceptVerifiedOffer(
        app: Context,
        log: DiagnosticLogger,
        ssid: String,
        pass: String,
        ips: List<String>,
        port: Int,
        pin: String,
        via: String,
    ) {
        val key = "$ssid:$port"
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == activeOfferKey && RelayStateHolder.state.clientConnected) {
            log.log("ignoring duplicate $via offer for already-connected $key")
            return
        }
        if (key == activeOfferKey && now - activeOfferAtMs < 6_000L) {
            log.log("ignoring rapid duplicate $via offer for $key")
            return
        }
        activeOfferKey = key
        activeOfferAtMs = now
        pocketActive.set(true)
        log.log("accepted Auto-Pilot offer via $via ssid=$ssid ips=$ips port=$port")
        RelayStateHolder.update {
            it.copy(
                autoPilotActive = true,
                autoPilotStatus = "Joining $ssid via $via (keeping 5G/4G active)…",
                lastError = null,
            )
        }
        HeadUnitAutoStart.carConnected(pocketShizukuToken)
        if (!AndroidAutoServer.isRunning() && HeadUnitAutoStart.enabled(app)) {
            Thread({ HeadUnitAutoStart.start(app) }, "AP-aa-warm").start()
        }
        joinDongleWifiAndTunnel(app, log, ssid, pass, ips, port, pin)
    }

    private fun handleIncomingOffer(app: Context, log: DiagnosticLogger, sock: BluetoothSocket) {
        try {
            val line = BufferedReader(InputStreamReader(sock.inputStream)).readLine() ?: return
            val obj = JSONObject(line)
            if (obj.optString("type") != OFFER_TYPE) return
            val ssid = obj.optString("ssid").trim()
            val pass = obj.optString("pass")
            val primaryIp = obj.optString("ip").trim()
            val ips = LinkedHashSet<String>()
            if (primaryIp.isNotBlank()) ips.add(primaryIp)
            obj.optJSONArray("ips")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotBlank()) ips.add(v)
                }
            }
            val port = obj.optInt("port", REVERSE_PORT)
            val remoteHash = obj.optString("pinHash").trim().lowercase()
            if (ssid.isBlank() || pass.isBlank() || ips.isEmpty() || port <= 0 || remoteHash.length != 64) {
                return
            }
            val localPin = AppSettings.relayPin(app)
            val localHash = NativeBridge.relayPinDigestHex(localPin).lowercase()
            val match = MessageDigest.isEqual(
                localHash.toByteArray(Charsets.UTF_8),
                remoteHash.toByteArray(Charsets.UTF_8),
            )
            val ack = JSONObject().apply {
                put("type", ACK_TYPE)
                put("ok", match)
            }.toString() + "\n"
            sock.outputStream.write(ack.toByteArray(Charsets.UTF_8))
            sock.outputStream.flush()
            if (!match) {
                log.log("rejected Auto-Pilot offer from ${sock.remoteDevice?.address}: PIN mismatch")
                RelayStateHolder.update { it.copy(lastError = "Auto-Pilot PIN mismatch from Spare Phone") }
                return
            }
            acceptVerifiedOffer(app, log, ssid, pass, ips.toList(), port, localPin, via = "BT")
        } catch (e: Exception) {
            log.log("offer handling error: ${e.message}")
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun joinDongleWifiAndTunnel(
        app: Context,
        log: DiagnosticLogger,
        ssid: String,
        pass: String,
        dongleIps: List<String>,
        port: Int,
        pin: String,
    ) {
        releaseWifiRequest(app)
        val isLocked = runCatching {
            app.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == true
        }.getOrDefault(false)
        // When screen is locked in pocket, Shizuku `cmd wifi connect-network` joins silently
        // without any user popup (WifiNetworkSpecifier requires screen interaction on Android 11+).
        // When unlocked, prefer WifiNetworkSpecifier first so Samsung/Pixel keeps 5G/4G cellular
        // as the active internet route without dropping the no-internet Spare Phone Wi-Fi!
        if (isLocked && HeadUnitAutoStart.isShizukuReady()) {
            Thread({
                if (HeadUnitAutoStart.tryShizukuWifiConnect(app, ssid, pass)) {
                    val deadline = System.currentTimeMillis() + 8_000L
                    var wifiNet: Network? = null
                    var reachable = false
                    while (pocketActive.get() && System.currentTimeMillis() < deadline) {
                        wifiNet = RelayManager.findWifiNetwork(app)
                        if (wifiNet != null && canReachAny(wifiNet, dongleIps, port)) {
                            reachable = true
                            break
                        }
                        Thread.sleep(500L)
                    }
                    if (pocketActive.get() && reachable) {
                        log.log("joined $ssid silently via Shizuku (locked pocket) — starting self-healing reverse tunnel")
                        startReverseTunnelLoop(app, log, wifiNet, dongleIps, port, pin)
                        return@Thread
                    }
                }
                if (pocketActive.get()) {
                    mainHandler.post { requestWifiSpecifier(app, log, ssid, pass, dongleIps, port, pin) }
                }
            }, "AP-shizuku-wifi").start()
            return
        }
        requestWifiSpecifier(app, log, ssid, pass, dongleIps, port, pin)
    }

    private fun canReachAny(network: Network?, ips: List<String>, port: Int): Boolean {
        for (ip in ips) {
            val ok = runCatching {
                val s = network?.socketFactory?.createSocket() ?: Socket()
                s.use {
                    it.connect(InetSocketAddress(ip, port), 800)
                }
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun requestWifiSpecifier(
        app: Context,
        log: DiagnosticLogger,
        ssid: String,
        pass: String,
        dongleIps: List<String>,
        port: Int,
        pin: String,
    ) {
        releaseWifiRequest(app)
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(pass)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // Keep cellular data 100% active for Maps, Spotify, WhatsApp!
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                log.log("joined Spare Phone local Wi-Fi ($ssid) — starting self-healing reverse tunnel")
                startReverseTunnelLoop(app, log, network, dongleIps, port, pin)
            }

            override fun onUnavailable() {
                log.log("WifiNetworkSpecifier unavailable for $ssid")
                RelayStateHolder.update {
                    it.copy(autoPilotStatus = "Open AutoForge on Main Phone to approve $ssid (or enable Shizuku)")
                }
            }

            override fun onLost(network: Network) {
                log.log("lost Spare Phone local Wi-Fi ($ssid)")
                NativeBridge.relayReverseClientStop()
                RelayStateHolder.update {
                    it.copy(clientConnected = false, connectedPeer = null, autoPilotStatus = "Waiting for Spare Phone…")
                }
            }
        }
        wifiNetworkCallback = cb
        runCatching { cm.requestNetwork(request, cb, 25_000) }
            .onFailure { log.log("requestNetwork failed: ${it.message}") }
    }

    /**
     * Self-healing reverse tunnel loop: maintains a standby authenticated tunnel so
     * Android Auto opens lazily on demand (never timing out) and automatically
     * re-arms a fresh standby tunnel whenever a car session ends or retries.
     */
    private fun startReverseTunnelLoop(
        app: Context,
        log: DiagnosticLogger,
        network: Network?,
        dongleIps: List<String>,
        port: Int,
        pin: String,
    ) {
        NativeBridge.relayReverseClientStop()
        activeClientThread?.interrupt()
        val t = Thread({
            var consecutiveFails = 0
            var everConnected = false
            while (pocketActive.get() && !Thread.currentThread().isInterrupted) {
                var connectedIp: String? = null
                var detachedFd = -1
                for (ip in dongleIps) {
                    if (!pocketActive.get()) break
                    var sock: Socket? = null
                    try {
                        sock = network?.socketFactory?.createSocket() ?: Socket()
                        runCatching {
                            sock.sendBufferSize = 262_144
                            sock.receiveBufferSize = 262_144
                            sock.trafficClass = 0x10 // IPTOS_LOWDELAY
                        }
                        sock.connect(InetSocketAddress(ip, port), 2_500)
                        sock.tcpNoDelay = true
                        // Dup the underlying OS fd before closing the Java Socket so Rust owns an
                        // exclusive kernel fd with zero CloseGuard / GC finalizer races on Android 10-17.
                        val wrapped = ParcelFileDescriptor.fromSocket(sock)
                        detachedFd = ParcelFileDescriptor.dup(wrapped.fileDescriptor).detachFd()
                        connectedIp = ip
                        break
                    } catch (e: Exception) {
                        log.log("reverse connect to $ip:$port failed: ${e.message}")
                    } finally {
                        runCatching { sock?.close() }
                    }
                }
                if (detachedFd < 0 || connectedIp == null) {
                    consecutiveFails++
                    if (consecutiveFails >= 12) {
                        log.log("reverse tunnel unreachable after $consecutiveFails attempts -- waiting for next offer")
                        break
                    }
                    val waitMs = when {
                        consecutiveFails <= 3 -> 1_000L
                        consecutiveFails <= 7 -> 2_000L
                        else -> 3_000L
                    }
                    try {
                        Thread.sleep(waitMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                consecutiveFails = 0
                everConnected = true
                // Silence all BLE scanning on Main Phone while actively streaming over Wi-Fi!
                BleAutoPilot.stopActiveBleScan(app)
                BleAutoPilot.disarmBackgroundBleScan(app)
                val band = RelayManager.activeWifiBandSummary(app)
                RelayStateHolder.update {
                    it.copy(
                        clientConnected = true,
                        connectedPeer = "Auto-Pilot ($connectedIp)",
                        autoPilotStatus = if (band != null) "Connected ($band)" else "Connected to Car Dongle via Auto-Pilot",
                        wifiBandInfo = band,
                        lastError = null,
                    )
                }
                val code = NativeBridge.relayReverseClientRunFd(detachedFd, pin, AndroidAutoServer.PORT)
                log.log("reverse client exited code=$code")
                if (code == 1) {
                    RelayStateHolder.update {
                        it.copy(clientConnected = false, connectedPeer = null, lastError = "Auto-Pilot PIN rejected by Spare Phone")
                    }
                    break
                } else if (code == 2) {
                    RelayStateHolder.update {
                        it.copy(lastError = "Starting Android Auto server on Main Phone…")
                    }
                    if (HeadUnitAutoStart.enabled(app)) {
                        HeadUnitAutoStart.start(app)
                    } else {
                        AndroidAutoServer.notifyNeedsTap(app)
                    }
                    try {
                        Thread.sleep(1_500L)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else {
                    RelayStateHolder.update {
                        it.copy(clientConnected = false, connectedPeer = null)
                    }
                    try {
                        Thread.sleep(800L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            activeOfferKey = null
            RelayStateHolder.update {
                it.copy(clientConnected = false, connectedPeer = null, wifiBandInfo = null)
            }
            if (pocketActive.get() && AppSettings.autoPilotBleEnabled(app)) {
                BleAutoPilot.startActiveBleScan(app)
            }
            if (AppSettings.isMainPhoneWirelessReady(app)) {
                BleAutoPilot.armBackgroundBleScan(app)
            }
            if (everConnected && HeadUnitAutoStart.enabled(app)) {
                HeadUnitAutoStart.carGone(app, pocketShizukuToken, stopServer = true)
            }
        }, "AutoPilot-rev-client").also { it.isDaemon = true }
        activeClientThread = t
        t.start()
    }

    @Suppress("DEPRECATION")
    private fun acquireLowLatencyWifiLock(app: Context, tag: String): WifiManager.WifiLock? = runCatching {
        val wm = app.applicationContext.getSystemService(WifiManager::class.java) ?: return@runCatching null
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wm.createWifiLock(mode, tag).apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    private fun releaseWifiLock(lock: WifiManager.WifiLock?) {
        runCatching { if (lock?.isHeld == true) lock.release() }
    }

    private fun releaseWifiRequest(app: Context) {
        val cb = wifiNetworkCallback ?: return
        wifiNetworkCallback = null
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun hasBtConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasHotspotPermission(context: Context): Boolean {
        val nearbyOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        val fineOk = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return nearbyOk || fineOk
    }
}
