package dev.caraalink.relay

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.nativebridge.RelayHostCallback
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import java.net.Inet4Address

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

    @Suppress("DEPRECATION")
    fun wifiGatewayIp(context: Context): String? {
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val net = cm?.activeNetwork
            val props = net?.let { cm.getLinkProperties(it) }
            val gw = props?.routes
                ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                ?.gateway as? Inet4Address
            if (gw != null && gw.hostAddress != "0.0.0.0") {
                return gw.hostAddress
            }
        }
        runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val ip = wm?.dhcpInfo?.gateway ?: 0
            if (ip != 0) {
                return "${ip and 0xff}.${(ip ushr 8) and 0xff}.${(ip ushr 16) and 0xff}.${(ip ushr 24) and 0xff}"
            }
        }
        return null
    }

    fun discoverHost(context: Context, timeoutMs: Long = 2_500L): DiscoveredRelayHost? {
        val raw = NativeBridge.relayDiscoverHostJson(
            wifiGatewayIp(context),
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
