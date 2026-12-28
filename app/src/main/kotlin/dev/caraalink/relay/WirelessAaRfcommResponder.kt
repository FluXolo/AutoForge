package dev.caraalink.relay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.nativebridge.WirelessAaAcceptorCallback
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware-grade Wireless Android Auto Bluetooth RFCOMM Responder for Spare Phone (`CAR_DONGLE`) mode.
 *
 * Emulates the exact Bluetooth RFCOMM bootstrap (`4de17a00-52cb-11e6-bdf4-0800200c9a66`) and
 * TCP port `5288` listener of a standalone Wireless Android Auto hardware dongle (AAWireless /
 * Motorola MA1). Any Bluetooth-paired Android phone (official Google Android Auto, standalone
 * BetterAuto, or a passenger's phone) connects wirelessly with zero companion app installed on
 * the phone!
 *
 * All protobuf encoding/decoding and bidirectional TCP stream splicing live in Rust
 * (`aa-proto::wireless_rfcomm`).
 */
@SuppressLint("MissingPermission")
object WirelessAaRfcommResponder {

    /** Official Android Auto Wireless RFCOMM Service UUID. */
    val WIRELESS_AA_UUID: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")
    const val WIRELESS_AA_TCP_PORT = 5288
    private const val FALLBACK_BSSID = "02:41:46:57:41:41"

    private val running = AtomicBoolean(false)
    private val rfcommListening = AtomicBoolean(false)
    @Volatile private var acceptorHandle: Long = 0L
    @Volatile private var localAaPort: Int = 0
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var outboundThread: Thread? = null
    @Volatile private var currentProfile: DongleApProfile? = null

    data class DongleApProfile(
        val ipAddress: String,
        val port: Int,
        val ssid: String,
        val password: String,
        val bssid: String,
        val is5Ghz: Boolean,
    ) {
        fun toJson(): String = JSONObject().apply {
            put("ipAddress", ipAddress)
            put("port", port)
            put("ssid", ssid)
            put("password", password)
            put("bssid", bssid)
            put("securityMode", if (password.isBlank()) 1 else 8) // OPEN=1, WPA2_PERSONAL=8
            put("is5ghz", is5Ghz)
        }.toString()
    }

    fun isRunning(): Boolean = running.get()

    /**
     * Returns the loopback port (`127.0.0.1:<port>`) when a native Wireless AA phone is currently
     * connected to our TCP `5288` acceptor, or `0` otherwise.
     */
    fun connectedLocalAaPort(): Int {
        val h = acceptorHandle
        if (!running.get() || h == 0L) return 0
        return if (NativeBridge.waaAcceptorIsConnected(h)) localAaPort else 0
    }

    /**
     * Starts or updates the RFCOMM responder & TCP `5288` acceptor with the Spare Phone's active
     * hotspot credentials. Safe to call repeatedly as local AP IP becomes available.
     */
    @Synchronized
    fun startOrUpdate(
        context: Context,
        ssid: String,
        password: String,
        ipAddress: String,
        is5Ghz: Boolean,
        bssidHint: String? = null,
    ) {
        val app = context.applicationContext
        if (!AppSettings.dongleNativeWirelessAa(app)) return
        val log = DiagnosticLogger(app, "waa-rfcomm")

        val bssid = bssidHint?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
            ?: detectSoftApBssid()
            ?: FALLBACK_BSSID

        // Start Rust TCP 5288 acceptor first so we know the actual port.
        if (acceptorHandle == 0L) {
            val h = NativeBridge.waaAcceptorStart(
                WIRELESS_AA_TCP_PORT,
                object : WirelessAaAcceptorCallback {
                    override fun onLog(line: String) = log.log(line)

                    override fun onPhoneConnected(peer: String, localAaPort: Int) {
                        this@WirelessAaRfcommResponder.localAaPort = localAaPort
                        BleAutoPilot.stopBeacon(app)
                        RelayStateHolder.update {
                            it.copy(
                                nativeWaaActive = true,
                                clientConnected = true,
                                connectedPeer = "Wireless AA ($peer)",
                                autoPilotStatus = "Native Wireless AA phone connected ($peer)",
                                lastError = null,
                            )
                        }
                    }

                    override fun onPhoneDisconnected(peer: String) {
                        RelayStateHolder.update {
                            it.copy(
                                clientConnected = false,
                                connectedPeer = null,
                                autoPilotStatus = "Native Wireless AA ready · Waiting for paired phone…",
                            )
                        }
                    }
                },
            )
            if (h == 0L) {
                log.log("failed to bind WirelessAaAcceptor on port $WIRELESS_AA_TCP_PORT")
                return
            }
            acceptorHandle = h
            localAaPort = NativeBridge.waaAcceptorLocalPort(h)
        }

        val actualPort = NativeBridge.waaAcceptorListenPort(acceptorHandle)
            .takeIf { it > 0 } ?: WIRELESS_AA_TCP_PORT
        currentProfile = DongleApProfile(
            ipAddress = ipAddress,
            port = actualPort,
            ssid = ssid,
            password = password,
            bssid = bssid,
            is5Ghz = is5Ghz,
        )

        running.set(true)
        RelayStateHolder.update { it.copy(nativeWaaActive = true) }

        if (rfcommListening.get()) return
        if (!hasBtConnectPermission(app)) {
            log.log("BLUETOOTH_CONNECT missing -- native Wireless AA RFCOMM listener skipped (TCP $actualPort still active)")
            return
        }
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            log.log("Bluetooth off -- native Wireless AA RFCOMM listener will start once BT enables")
            return
        }
        if (!rfcommListening.compareAndSet(false, true)) return

        startAcceptLoop(adapter, log)
        startPairedOutboundPoke(app, adapter, log)
    }

    @Synchronized
    fun stop() {
        running.set(false)
        rfcommListening.set(false)
        currentProfile = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        outboundThread?.interrupt()
        outboundThread = null
        val h = acceptorHandle
        acceptorHandle = 0L
        localAaPort = 0
        if (h != 0L) {
            NativeBridge.waaAcceptorDestroy(h)
        }
        RelayStateHolder.update { it.copy(nativeWaaActive = false) }
    }

    private fun startAcceptLoop(adapter: BluetoothAdapter, log: DiagnosticLogger) {
        val t = Thread({
            try {
                val srv = runCatching {
                    adapter.listenUsingRfcommWithServiceRecord("AutoForge Wireless AA", WIRELESS_AA_UUID)
                }.getOrElse {
                    adapter.listenUsingInsecureRfcommWithServiceRecord("AutoForge Wireless AA", WIRELESS_AA_UUID)
                }
                serverSocket = srv
                log.log("Native Wireless AA RFCOMM listening on UUID $WIRELESS_AA_UUID (TCP port ${currentProfile?.port})")
                while (running.get()) {
                    val sock = try {
                        srv.accept()
                    } catch (_: Exception) {
                        if (!running.get()) break
                        continue
                    }
                    val remoteName = runCatching { sock.remoteDevice?.name }.getOrNull()
                        ?: runCatching { sock.remoteDevice?.address }.getOrNull()
                        ?: "Bluetooth phone"
                    log.log("RFCOMM incoming connection from $remoteName")
                    Thread({ handleRfcommSession(sock, remoteName, log) }, "WAA-rfcomm-peer")
                        .apply { isDaemon = true; start() }
                }
            } catch (e: Exception) {
                if (running.get()) log.log("RFCOMM accept loop error: ${e.message}")
            } finally {
                rfcommListening.set(false)
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }, "WAA-rfcomm-accept").apply { isDaemon = true }
        acceptThread = t
        t.start()
    }

    /**
     * Just like commercial AAWireless/Carlinkit dongles, proactively nudges the paired Main Phone's
     * Wireless AA RFCOMM listener when the car powers on so official Android Auto connects without
     * touching the phone!
     */
    private fun startPairedOutboundPoke(app: Context, adapter: BluetoothAdapter, log: DiagnosticLogger) {
        val t = Thread({
            // Give local hotspot & RFCOMM server 1.5s to settle before initiating outbound poke.
            try {
                Thread.sleep(1_500L)
            } catch (_: InterruptedException) {
                return@Thread
            }
            while (running.get() && !Thread.currentThread().isInterrupted) {
                if (connectedLocalAaPort() > 0 || AutoPilotWireless.dongleLocalAaPort() > 0) {
                    try {
                        Thread.sleep(3_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                val targetAddr = AppSettings.donglePairedMainAddress(app)
                if (!targetAddr.isNullOrBlank()) {
                    val dev = runCatching { adapter.getRemoteDevice(targetAddr) }.getOrNull()
                    if (dev != null) {
                        var sock: BluetoothSocket? = null
                        try {
                            sock = dev.createRfcommSocketToServiceRecord(WIRELESS_AA_UUID)
                            sock.connect()
                            val name = runCatching { dev.name }.getOrNull() ?: targetAddr
                            log.log("Outbound Wireless AA RFCOMM connected to $name")
                            handleRfcommSession(sock, name, log)
                        } catch (_: Exception) {
                            runCatching { sock?.close() }
                        }
                    }
                }
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "WAA-rfcomm-poke").apply { isDaemon = true }
        outboundThread = t
        t.start()
    }

    private fun handleRfcommSession(sock: BluetoothSocket, peerName: String, log: DiagnosticLogger) {
        val prof = currentProfile
        if (prof == null) {
            runCatching { sock.close() }
            return
        }
        val input = DataInputStream(sock.inputStream)
        val output = DataOutputStream(sock.outputStream)
        val startSent = AtomicBoolean(false)
        val writeLock = Any()

        fun writeRaw(bytes: ByteArray) {
            synchronized(writeLock) {
                output.write(bytes)
                output.flush()
            }
        }

        try {
            // Step 1: Send WifiVersionRequest (compatible with official Google AA & BetterAuto).
            writeRaw(NativeBridge.waaBuildVersionRequest(prof.is5Ghz))
            log.log("[$peerName] sent WifiVersionRequest (5GHz=${prof.is5Ghz})")

            // Step 2: Fallback nudge if an older AA phone skips WifiVersionResponse and awaits WifiStartRequest.
            Thread({
                try {
                    Thread.sleep(1_500L)
                    if (running.get() && sock.isConnected && startSent.compareAndSet(false, true)) {
                        val p = currentProfile ?: prof
                        writeRaw(NativeBridge.waaBuildStartRequest(p.ipAddress, p.port))
                        log.log("[$peerName] fallback WifiStartRequest(${p.ipAddress}:${p.port})")
                    }
                } catch (_: Throwable) {
                }
            }, "WAA-start-fallback").apply { isDaemon = true; start() }

            while (running.get()) {
                val len = input.readUnsignedShort()
                val msgId = input.readUnsignedShort()
                if (len > 32_768) {
                    log.log("[$peerName] oversized RFCOMM frame ($len B) -- closing")
                    break
                }
                val payload = ByteArray(len)
                input.readFully(payload)

                if (msgId == 5 || msgId == 1 || msgId == 7) {
                    startSent.set(true)
                }

                val activeProf = currentProfile ?: prof
                val stepJson = NativeBridge.waaHandlePhoneFrameJson(activeProf.toJson(), msgId, payload)
                    ?: continue
                val step = JSONObject(stepJson)
                val event = step.optString("event")
                if (event.isNotBlank() && event != "ping -> pong" && event != "pong received") {
                    log.log("[$peerName] $event")
                }
                val replies = step.optJSONArray("repliesHex")
                if (replies != null) {
                    for (i in 0 until replies.length()) {
                        val hex = replies.optString(i)
                        if (hex.isNotEmpty()) {
                            writeRaw(hexToBytes(hex))
                        }
                    }
                }
                if (!step.isNull("connectionStatus")) {
                    val code = step.optInt("connectionStatus", -99)
                    RelayStateHolder.update {
                        it.copy(
                            autoPilotStatus = if (code == 0) {
                                "Phone joined Wi-Fi · Starting Wireless AA…"
                            } else {
                                "Phone Wi-Fi status $code · Waiting for retry…"
                            },
                        )
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                log.log("[$peerName] RFCOMM session ended: ${e.message}")
            }
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun detectSoftApBssid(): String? = runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        val candidates = ArrayList<Pair<Int, String>>()
        for (iface in ifaces) {
            if (!iface.isUp || iface.isLoopback) continue
            val mac = iface.hardwareAddress ?: continue
            if (mac.size != 6) continue
            val formatted = mac.joinToString(":") { "%02X".format(it) }
            if (formatted == "00:00:00:00:00:00" || formatted == "02:00:00:00:00:00") continue
            val n = iface.name.lowercase()
            val prio = when {
                n.startsWith("swlan") || n.startsWith("ap") || n.startsWith("p2p") -> 0
                n.startsWith("wlan") -> 1
                else -> 2
            }
            candidates.add(prio to formatted)
        }
        candidates.minByOrNull { it.first }?.second
    }.getOrNull()

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val len = clean.length / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hasBtConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
