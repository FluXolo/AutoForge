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

    // ---- Pocket (Main Phone) state ----
    private val pocketActive = AtomicBoolean(false)
    @Volatile private var btServerSocket: BluetoothServerSocket? = null
    @Volatile private var pocketAcceptThread: Thread? = null
    @Volatile private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var activeClientThread: Thread? = null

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

        startLocalHotspotOrP2p(app, log, pin)
    }

    fun stopDongleAutoPilot(context: Context) {
        if (!dongleActive.compareAndSet(true, false)) return
        val app = context.applicationContext
        val log = DiagnosticLogger(app, "autopilot-dongle")
        log.log("stopping Auto-Pilot Car Dongle mode")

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
        restoreSpareBrightness(app, log)

        RelayStateHolder.update {
            it.copy(
                autoPilotActive = false,
                clientConnected = false,
                connectedPeer = null,
                autoPilotStatus = null,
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
                        log.log("LocalOnlyHotspot up ssid=$ssid")
                        RelayStateHolder.update {
                            it.copy(autoPilotStatus = "Hotspot ready ($ssid) · Reaching Main phone…")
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
        runCatching {
            pm.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mainHandler.postDelayed({
                        if (!dongleActive.get()) return@postDelayed
                        runCatching {
                            pm.requestGroupInfo(ch) { group ->
                                val ssid = group?.networkName
                                val pass = group?.passphrase
                                if (!ssid.isNullOrBlank() && !pass.isNullOrBlank() && dongleActive.get()) {
                                    log.log("Wi-Fi Direct GO ready ssid=$ssid")
                                    RelayStateHolder.update {
                                        it.copy(autoPilotStatus = "Wi-Fi Direct ready ($ssid) · Reaching Main phone…")
                                    }
                                    startOfferLoop(app, log, ssid, pass, pin)
                                }
                            }
                        }
                    }, 800L)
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

    private fun startOfferLoop(app: Context, log: DiagnosticLogger, ssid: String, pass: String, pin: String) {
        offerThread?.interrupt()
        val t = Thread({
            val pinHash = NativeBridge.relayPinDigestHex(pin)
            var warnedMissingAddr = false
            while (dongleActive.get() && !Thread.currentThread().isInterrupted) {
                if (reverseBridgeHandle != 0L && NativeBridge.relayReverseBridgeIsConnected(reverseBridgeHandle)) {
                    try {
                        Thread.sleep(2_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                // Re-read dynamically every cycle so picking Main Phone in UI takes effect immediately.
                val mainAddr = AppSettings.donglePairedMainAddress(app)
                if (mainAddr.isNullOrBlank()) {
                    if (!warnedMissingAddr) {
                        warnedMissingAddr = true
                        log.log("no paired Main Phone selected yet for Auto-Pilot BT handoff")
                        RelayStateHolder.update {
                            it.copy(autoPilotStatus = "Hotspot ready ($ssid) · Pair & select your Main Phone in Wireless")
                        }
                    }
                    try {
                        Thread.sleep(3_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                warnedMissingAddr = false
                val ips = detectLocalApIps()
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
        if (!hasBtConnectPermission(app)) {
            log.log("BLUETOOTH_CONNECT not granted -- skipping Auto-Pilot BT listener")
            pocketActive.set(false)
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
                log.log("Auto-Pilot BT RFCOMM listener ready")
                RelayStateHolder.update {
                    it.copy(autoPilotActive = true, autoPilotStatus = "Listening for Spare Phone (Bluetooth + Hotspot)…")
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
        NativeBridge.relayReverseClientStop()
        runCatching { btServerSocket?.close() }
        btServerSocket = null
        pocketAcceptThread?.interrupt()
        pocketAcceptThread = null
        activeClientThread?.interrupt()
        activeClientThread = null
        releaseWifiRequest(context.applicationContext)
        RelayStateHolder.update {
            it.copy(autoPilotActive = false, autoPilotStatus = null)
        }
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
            log.log("accepted Auto-Pilot offer ssid=$ssid ips=$ips port=$port")
            RelayStateHolder.update {
                it.copy(autoPilotStatus = "Joining $ssid (keeping 5G/4G active)…", lastError = null)
            }
            if (!AndroidAutoServer.isRunning() && HeadUnitAutoStart.enabled(app)) {
                Thread({ HeadUnitAutoStart.start(app) }, "AP-aa-warm").start()
            }
            joinDongleWifiAndTunnel(app, log, ssid, pass, ips.toList(), port, localPin)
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
        // Prefer Shizuku `cmd wifi connect-network` when available: connects silently
        // even with screen locked in pocket (whereas WifiNetworkSpecifier fails in background).
        if (HeadUnitAutoStart.isShizukuReady()) {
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
                        log.log("joined $ssid silently via Shizuku — starting self-healing reverse tunnel")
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
            while (pocketActive.get() && !Thread.currentThread().isInterrupted) {
                var connectedIp: String? = null
                var detachedFd = -1
                for (ip in dongleIps) {
                    if (!pocketActive.get()) break
                    var sock: Socket? = null
                    try {
                        sock = network?.socketFactory?.createSocket() ?: Socket()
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
                    if (consecutiveFails >= 6) {
                        log.log("reverse tunnel unreachable after $consecutiveFails attempts -- waiting for next offer")
                        break
                    }
                    try {
                        Thread.sleep(1_500L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                consecutiveFails = 0
                RelayStateHolder.update {
                    it.copy(
                        clientConnected = true,
                        connectedPeer = "Auto-Pilot ($connectedIp)",
                        autoPilotStatus = "Connected to Car Dongle via Auto-Pilot",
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
            RelayStateHolder.update {
                it.copy(clientConnected = false, connectedPeer = null)
            }
        }, "AutoPilot-rev-client").also { it.isDaemon = true }
        activeClientThread = t
        t.start()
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
