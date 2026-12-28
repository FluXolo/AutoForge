package dev.caraalink.relay

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.nativebridge.RelayHostCallback
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

data class DiscoveredRelayHost(
    val ip: String,
    val port: Int,
    val name: String,
    val aaReady: Boolean,
)

data class RelayUiState(
    val hostRunning: Boolean = false,
    val clientConnected: Boolean = false,
    val connectedPeer: String? = null,
    val lastError: String? = null,
    val discoveredHost: DiscoveredRelayHost? = null,
    val autoPilotActive: Boolean = false,
    val autoPilotStatus: String? = null,
    val bleBeaconActive: Boolean = false,
    val nativeWaaActive: Boolean = false,
    val wifiBandInfo: String? = null,
)

object RelayStateHolder {
    @Volatile
    var state: RelayUiState = RelayUiState()
        private set

    private val listeners = mutableListOf<(RelayUiState) -> Unit>()

    @Synchronized
    fun update(transform: (RelayUiState) -> RelayUiState) {
        state = transform(state)
        listeners.toList().forEach { it(state) }
    }

    @Synchronized
    fun addListener(listener: (RelayUiState) -> Unit) {
        listeners.add(listener)
    }

    @Synchronized
    fun removeListener(listener: (RelayUiState) -> Unit) {
        listeners.remove(listener)
    }
}

object RelayManager {

    @Volatile
    private var hostHandle: Long = 0L

    private val COMMON_HOTSPOT_GATEWAYS = listOf(
        "192.168.43.1",
        "192.168.49.1",
        "192.168.137.1",
        "192.168.187.1",
        "192.168.225.1",
    )

    /** Returns local hotspot/Wi-Fi IPv4 addresses on this device (AP interfaces ranked first). */
    fun localLanIps(): List<String> {
        val ap = LinkedHashSet<String>()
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
                            name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("p2p") -> ap.add(ip)
                            name.startsWith("wlan") -> wlan.add(ip)
                            else -> other.add(ip)
                        }
                    }
                }
            }
        }
        return (ap + wlan + other).toList()
    }

    /** Returns true if this device's Wi-Fi chip supports the 5 GHz band. */
    fun is5GHzSupported(context: Context): Boolean = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)?.is5GHzBandSupported == true
    }.getOrDefault(false)

    /** Best-effort summary of the active Wi-Fi link band + speed (e.g., "5 GHz · 433 Mbps"). */
    @Suppress("DEPRECATION")
    fun activeWifiBandSummary(context: Context): String? = runCatching {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return@runCatching null
        val info = wm.connectionInfo ?: return@runCatching null
        val freq = info.frequency
        if (freq <= 0) return@runCatching null
        val band = when {
            freq >= 5900 -> "6 GHz"
            freq >= 4900 -> "5 GHz"
            else -> "2.4 GHz"
        }
        val speed = info.linkSpeed
        if (speed > 0) "$band · $speed Mbps" else band
    }.getOrNull()

    /** Finds the active Wi-Fi [Network] even when cellular is the default internet route. */
    @Suppress("DEPRECATION")
    fun findWifiNetwork(context: Context): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return runCatching {
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
        }.getOrNull()
    }

    /**
     * Collects all plausible Main Phone hotspot / LAN gateway IPs across every
     * `TRANSPORT_WIFI` network (works even when the Spare Phone has cellular active
     * or the hotspot has no internet).
     */
    @Suppress("DEPRECATION")
    fun wifiGatewayCandidates(context: Context): String? {
        val ips = LinkedHashSet<String>()
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            val nets = buildList {
                cm.allNetworks.forEach { net ->
                    val caps = cm.getNetworkCapabilities(net)
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(net)
                }
                cm.activeNetwork?.let { if (!contains(it)) add(it) }
            }
            for (net in nets) {
                val props = cm.getLinkProperties(net) ?: continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val dhcp = props.dhcpServerAddress
                    if (dhcp is Inet4Address && dhcp.hostAddress != "0.0.0.0") {
                        dhcp.hostAddress?.let { ips.add(it) }
                    }
                }
                props.routes.forEach { route ->
                    val gw = route.gateway
                    if (gw is Inet4Address && gw.hostAddress != "0.0.0.0") {
                        gw.hostAddress?.let { ips.add(it) }
                    }
                }
                props.linkAddresses.forEach { la ->
                    val addr = la.address
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        val b = addr.address
                        val host1 = "${b[0].toInt() and 0xff}.${b[1].toInt() and 0xff}.${b[2].toInt() and 0xff}.1"
                        ips.add(host1)
                    }
                }
            }
        }
        runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val ip = wm?.dhcpInfo?.gateway ?: 0
            if (ip != 0) {
                ips.add("${ip and 0xff}.${(ip ushr 8) and 0xff}.${(ip ushr 16) and 0xff}.${(ip ushr 24) and 0xff}")
            }
        }
        ips.addAll(COMMON_HOTSPOT_GATEWAYS)
        return ips.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    fun wifiGatewayIp(context: Context): String? =
        wifiGatewayCandidates(context)?.substringBefore(',')

    fun discoverHost(context: Context, timeoutMs: Long = 2_500L): DiscoveredRelayHost? {
        val raw = NativeBridge.relayDiscoverHostJson(
            wifiGatewayCandidates(context),
            AppSettings.relaySavedHostIp(context),
            timeoutMs,
        ) ?: return null
        val parsed = runCatching {
            val obj = JSONObject(raw)
            val ip = obj.optString("ip")
            val port = obj.optInt("port", 0)
            if (ip.isBlank() || port <= 0) return@runCatching null
            DiscoveredRelayHost(
                ip = ip,
                port = port,
                name = obj.optString("name", "Main Phone").ifBlank { "Main Phone" },
                aaReady = obj.optBoolean("aaReady", false),
            )
        }.getOrNull() ?: return null
        AppSettings.setRelaySavedHostIp(context, parsed.ip)
        RelayStateHolder.update { it.copy(discoveredHost = parsed, lastError = null) }
        return parsed
    }

    @Synchronized
    fun startHost(context: Context, onNeedsAa: () -> Unit): Boolean {
        if (hostHandle != 0L) return true
        val app = context.applicationContext
        val logger = DiagnosticLogger(app, "relay-host")
        val pin = AppSettings.relayPin(app)
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Main Phone" }
        val handle = NativeBridge.relayHostStart(
            pin,
            deviceName,
            object : RelayHostCallback {
                override fun onLog(line: String) = logger.log(line)

                override fun isAaServerRunning(): Boolean = AndroidAutoServer.isRunning()

                override fun onNeedsAaServer() {
                    logger.log("Spare car dongle connected and asked for Android Auto server")
                    onNeedsAa()
                }

                override fun onClientConnected(peer: String) {
                    // Silence BLE scanning immediately while streaming so zero 2.4 GHz scans or
                    // 300ms BroadcastReceiver wakeups interfere with the video tunnel!
                    BleAutoPilot.stopActiveBleScan(app)
                    BleAutoPilot.disarmBackgroundBleScan(app)
                    RelayStateHolder.update {
                        it.copy(
                            hostRunning = true,
                            clientConnected = true,
                            connectedPeer = peer,
                            lastError = null,
                        )
                    }
                }

                override fun onClientDisconnected(peer: String) {
                    RelayStateHolder.update {
                        it.copy(
                            clientConnected = false,
                            connectedPeer = null,
                        )
                    }
                    if (hostHandle != 0L && AppSettings.autoPilotBleEnabled(app)) {
                        BleAutoPilot.startActiveBleScan(app)
                    }
                    if (AppSettings.pocketAlwaysReady(app) && AppSettings.autoPilotBleEnabled(app)) {
                        BleAutoPilot.armBackgroundBleScan(app)
                    }
                }

                override fun onBadPin(peer: String) {
                    RelayStateHolder.update {
                        it.copy(lastError = "Wrong pairing PIN from $peer")
                    }
                }
            },
        )
        if (handle == 0L) {
            RelayStateHolder.update { it.copy(hostRunning = false, lastError = "Could not open relay port 18527/18528") }
            return false
        }
        hostHandle = handle
        RelayStateHolder.update {
            it.copy(hostRunning = true, clientConnected = false, connectedPeer = null, lastError = null)
        }
        AutoPilotWireless.startPocketAutoPilotListener(app)
        return true
    }

    @Synchronized
    fun stopHost(context: Context? = null) {
        val h = hostHandle
        hostHandle = 0L
        if (h != 0L) {
            NativeBridge.relayHostDestroy(h)
        }
        if (context != null) {
            AutoPilotWireless.stopPocketAutoPilotListener(context)
        }
        RelayStateHolder.update {
            it.copy(hostRunning = false, clientConnected = false, connectedPeer = null, autoPilotActive = false, autoPilotStatus = null)
        }
    }
}
