package dev.caraalink.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

/**
 * ELM327 Bluetooth Classic SPP OBD-II telemetry & fault code manager.
 *
 * Delegates all SAE J1979 Mode 01 PID formulas, `ATRV` voltage parsing, ISO-TP multi-frame
 * Mode 03/07 DTC decoding, and Mode 04 clear-code validation to Rust `bridge-core::obd2`.
 */
@SuppressLint("MissingPermission")
object ObdManager {

    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    enum class State { DISCONNECTED, CONNECTING, INITIALIZING, CONNECTED, DEMO, ERROR }

    data class ObdDtc(
        val code: String,
        val category: String,
        val description: String,
        val pending: Boolean,
    )

    data class ObdSnapshot(
        val state: State = State.DISCONNECTED,
        val deviceName: String = "",
        val statusMessage: String = "",
        val lastError: String? = null,
        val rpm: Int? = null,
        val speedKmh: Int? = null,
        val coolantC: Int? = null,
        val mapKpa: Double? = null,
        val baroKpa: Double? = null,
        val boostKpa: Double? = null,
        val boostPsi: Double? = null,
        val throttlePct: Double? = null,
        val engineLoadPct: Double? = null,
        val stftPct: Double? = null,
        val ltftPct: Double? = null,
        val batteryVolts: Double? = null,
        val intakeTempC: Int? = null,
        val fuelLevelPct: Double? = null,
        val oilTempC: Int? = null,
        val milOn: Boolean = false,
        val reportedDtcCount: Int = 0,
        val storedDtcs: List<ObdDtc> = emptyList(),
        val pendingDtcs: List<ObdDtc> = emptyList(),
        val lastDtcScanAtMs: Long = 0L,
        val lastUpdatedMs: Long = 0L,
    ) {
        val isLive: Boolean get() = state == State.CONNECTED || state == State.DEMO

        fun compactHudText(useMph: Boolean = false): String {
            val parts = ArrayList<String>(4)
            rpm?.let { parts.add("$it RPM") }
            coolantC?.let { parts.add("${it}°C") }
            boostPsi?.let {
                val sign = if (it >= 0.0) "+" else ""
                parts.add("$sign${String.format(java.util.Locale.US, "%.1f", it)} psi")
            }
            batteryVolts?.let { parts.add("${String.format(java.util.Locale.US, "%.1f", it)}V") }
            if (parts.isEmpty() && speedKmh != null) {
                val spd = if (useMph) (speedKmh * 0.621371).toInt() else speedKmh
                parts.add("$spd ${if (useMph) "mph" else "km/h"}")
            }
            return parts.joinToString(" · ")
        }
    }

    private sealed class ObdCmd {
        data class ReadDtcs(val onDone: (List<ObdDtc>, List<ObdDtc>) -> Unit) : ObdCmd()
        data class ClearDtcs(val onDone: (Boolean) -> Unit) : ObdCmd()
    }

    private val _snapshot = MutableStateFlow(ObdSnapshot())
    val snapshot: StateFlow<ObdSnapshot> = _snapshot

    private val running = AtomicBoolean(false)
    private val cmdQueue = LinkedBlockingQueue<ObdCmd>()
    @Volatile private var activeSocket: BluetoothSocket? = null
    @Volatile private var workerThread: Thread? = null

    private val initCommands = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")
    private val fastPids = listOf("010C", "010D", "010B", "0111", "0104")
    private val slowPids = listOf("0105", "0133", "0106", "0107", "0142", "010F", "012F", "015C", "0101")

    fun autoConnectIfEnabled(context: Context) {
        if (!AppSettings.obdAutoConnect(context)) return
        val addr = AppSettings.obdDeviceAddress(context) ?: return
        val name = AppSettings.obdDeviceName(context) ?: addr
        if (_snapshot.value.state == State.CONNECTED || _snapshot.value.state == State.CONNECTING) return
        connect(context, addr, name)
    }

    @Synchronized
    fun connect(context: Context, address: String, name: String) {
        stop()
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            _snapshot.value = ObdSnapshot(
                state = State.ERROR,
                deviceName = name,
                lastError = "Bluetooth permission required",
            )
            return
        }
        val bm = app.getSystemService(BluetoothManager::class.java)
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _snapshot.value = ObdSnapshot(
                state = State.ERROR,
                deviceName = name,
                lastError = "Bluetooth is turned off",
            )
            return
        }
        if (!running.compareAndSet(false, true)) return
        _snapshot.value = ObdSnapshot(
            state = State.CONNECTING,
            deviceName = name,
            statusMessage = "Connecting to $name…",
        )
        val log = DiagnosticLogger(app, "obd2")
        val t = Thread({
            runLiveLoop(adapter.getRemoteDevice(address), name, log)
        }, "AF-OBD2").apply { isDaemon = true }
        workerThread = t
        t.start()
    }

    /** Starts a realistic synthetic Geely Emgrand OBD-II simulation so users can test gauges without hardware. */
    @Synchronized
    fun startDemo() {
        stop()
        if (!running.compareAndSet(false, true)) return
        val t = Thread({
            var tick = 0
            val demoDtcs = listOf(
                ObdDtc("P0420", "Powertrain", "Catalyst System Efficiency Below Threshold (Bank 1)", false),
            )
            var currentStored = demoDtcs
            var currentPending = emptyList<ObdDtc>()
            while (running.get()) {
                val cmd = cmdQueue.poll()
                if (cmd is ObdCmd.ReadDtcs) {
                    cmd.onDone(currentStored, currentPending)
                } else if (cmd is ObdCmd.ClearDtcs) {
                    currentStored = emptyList()
                    currentPending = emptyList()
                    cmd.onDone(true)
                }
                val wave = sin(tick * 0.25)
                val rpm = (1850 + (wave * 750).toInt()).coerceIn(750, 4800)
                val speed = (68 + (wave * 24).toInt()).coerceIn(0, 140)
                val map = 112.0 + wave * 28.0
                val baro = 101.0
                val boostKpa = NativeBridge.obdComputeBoostKpa(map, baro)
                val boostPsi = boostKpa * 0.1450377
                _snapshot.value = ObdSnapshot(
                    state = State.DEMO,
                    deviceName = "ELM327 Demo",
                    statusMessage = "Demo telemetry active",
                    rpm = rpm,
                    speedKmh = speed,
                    coolantC = 89 + (if (wave > 0.5) 1 else 0),
                    mapKpa = map,
                    baroKpa = baro,
                    boostKpa = boostKpa,
                    boostPsi = boostPsi,
                    throttlePct = 24.0 + wave * 14.0,
                    engineLoadPct = 36.0 + wave * 18.0,
                    stftPct = 1.6 + wave * 1.4,
                    ltftPct = -0.8,
                    batteryVolts = 14.1,
                    intakeTempC = 34,
                    fuelLevelPct = 68.0,
                    oilTempC = 94,
                    milOn = currentStored.isNotEmpty(),
                    reportedDtcCount = currentStored.size,
                    storedDtcs = currentStored,
                    pendingDtcs = currentPending,
                    lastDtcScanAtMs = System.currentTimeMillis(),
                    lastUpdatedMs = System.currentTimeMillis(),
                )
                tick++
                try {
                    Thread.sleep(400L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "AF-OBD2-Demo").apply { isDaemon = true }
        workerThread = t
        t.start()
    }

    @Synchronized
    fun stop() {
        running.set(false)
        cmdQueue.clear()
        activeSocket?.let { runCatching { it.close() } }
        activeSocket = null
        workerThread?.interrupt()
        workerThread = null
        _snapshot.value = ObdSnapshot(state = State.DISCONNECTED)
    }

    fun requestReadDtcs(onDone: (stored: List<ObdDtc>, pending: List<ObdDtc>) -> Unit = { _, _ -> }) {
        if (!_snapshot.value.isLive) {
            onDone(emptyList(), emptyList())
            return
        }
        cmdQueue.offer(ObdCmd.ReadDtcs(onDone))
    }

    fun requestClearDtcs(onDone: (Boolean) -> Unit = {}) {
        if (!_snapshot.value.isLive) {
            onDone(false)
            return
        }
        cmdQueue.offer(ObdCmd.ClearDtcs(onDone))
    }

    private fun runLiveLoop(device: BluetoothDevice, name: String, log: DiagnosticLogger) {
        var sock: BluetoothSocket? = null
        try {
            sock = openSppSocket(device, log)
            activeSocket = sock
            val input = sock.inputStream
            val output = sock.outputStream

            _snapshot.value = _snapshot.value.copy(
                state = State.INITIALIZING,
                statusMessage = "Initializing ELM327…",
            )
            for (cmd in initCommands) {
                if (!running.get()) return
                val resp = exchange(output, input, cmd, if (cmd == "ATZ") 2_500L else 1_200L)
                log.log("ELM init $cmd -> ${resp.replace("\r", " ").replace("\n", " ").take(60)}")
            }

            // Read initial adapter pin-16 battery voltage + stored DTC count.
            val atrv = NativeBridge.obdParseAtrvVolts(exchange(output, input, "ATRV", 1_000L))
            var cur = _snapshot.value.copy(
                state = State.CONNECTED,
                statusMessage = "Connected to $name",
                lastError = null,
                batteryVolts = if (atrv > 0.0) atrv else null,
                lastUpdatedMs = System.currentTimeMillis(),
            )
            _snapshot.value = cur

            var cycle = 0
            var slowIdx = 0
            val unsupportedPids = HashSet<String>()

            while (running.get()) {
                // Handle any queued on-demand DTC read/clear first.
                while (true) {
                    val cmd = cmdQueue.poll() ?: break
                    when (cmd) {
                        is ObdCmd.ReadDtcs -> {
                            val stored = parseDtcs(exchange(output, input, "03", 3_000L), pending = false)
                            val pending = parseDtcs(exchange(output, input, "07", 3_000L), pending = true)
                            cur = cur.copy(
                                storedDtcs = stored,
                                pendingDtcs = pending,
                                lastDtcScanAtMs = System.currentTimeMillis(),
                            )
                            _snapshot.value = cur
                            cmd.onDone(stored, pending)
                        }
                        is ObdCmd.ClearDtcs -> {
                            val raw = exchange(output, input, "04", 3_500L)
                            val ok = NativeBridge.obdIsClearAck(raw)
                            log.log("Mode 04 Clear DTC -> ok=$ok raw='${raw.take(40)}'")
                            if (ok) {
                                cur = cur.copy(
                                    storedDtcs = emptyList(),
                                    pendingDtcs = emptyList(),
                                    milOn = false,
                                    reportedDtcCount = 0,
                                    lastDtcScanAtMs = System.currentTimeMillis(),
                                )
                                _snapshot.value = cur
                            }
                            cmd.onDone(ok)
                        }
                    }
                }

                // Poll fast PIDs every cycle.
                for (pid in fastPids) {
                    if (!running.get()) return
                    if (pid in unsupportedPids) continue
                    val raw = exchange(output, input, pid, 900L)
                    if (raw.contains("NO DATA", ignoreCase = true) && cycle >= 2) {
                        unsupportedPids.add(pid)
                        continue
                    }
                    cur = applyPidReading(cur, pid, raw)
                }

                // Poll 2 slow PIDs per cycle so the ECU bus stays snappy (~4 Hz).
                for (i in 0 until 2) {
                    if (!running.get()) return
                    val pid = slowPids[slowIdx % slowPids.size]
                    slowIdx++
                    if (pid in unsupportedPids) continue
                    val raw = exchange(output, input, pid, 1_100L)
                    if (raw.contains("NO DATA", ignoreCase = true) && cycle >= 3) {
                        unsupportedPids.add(pid)
                        continue
                    }
                    cur = applyPidReading(cur, pid, raw)
                }

                // Refresh ATRV voltage every 8 cycles if ECU didn't provide PID 0142.
                if (cycle % 8 == 0 && "0142" in unsupportedPids) {
                    val v = NativeBridge.obdParseAtrvVolts(exchange(output, input, "ATRV", 900L))
                    if (v > 0.0) cur = cur.copy(batteryVolts = v)
                }

                cur = cur.copy(lastUpdatedMs = System.currentTimeMillis())
                _snapshot.value = cur
                cycle++
                try {
                    Thread.sleep(160L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                log.log("OBD-II error: ${e.message}")
                _snapshot.value = _snapshot.value.copy(
                    state = State.ERROR,
                    statusMessage = "Connection lost",
                    lastError = e.message ?: "OBD-II adapter disconnected",
                )
            }
        } finally {
            running.set(false)
            runCatching { sock?.close() }
            if (activeSocket === sock) activeSocket = null
        }
    }

    private fun openSppSocket(device: BluetoothDevice, log: DiagnosticLogger): BluetoothSocket {
        val attempts = listOf<Pair<String, () -> BluetoothSocket>>(
            "SPP secure" to { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            "SPP insecure" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            "RFCOMM ch1 fallback" to {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            },
        )
        var lastEx: Exception? = null
        for ((label, factory) in attempts) {
            var s: BluetoothSocket? = null
            try {
                s = factory()
                s.connect()
                log.log("OBD-II connected via $label")
                return s
            } catch (e: Exception) {
                lastEx = e
                runCatching { s?.close() }
                log.log("OBD-II $label failed: ${e.message}")
            }
        }
        throw lastEx ?: IOException("Unable to open Bluetooth SPP socket")
    }

    private fun exchange(output: OutputStream, input: InputStream, cmd: String, timeoutMs: Long): String {
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(128)
        while (System.currentTimeMillis() < deadline && running.get()) {
            val avail = runCatching { input.available() }.getOrDefault(0)
            if (avail > 0) {
                val n = input.read(buf, 0, minOf(avail, buf.size))
                if (n <= 0) throw IOException("OBD stream closed")
                val chunk = String(buf, 0, n, Charsets.US_ASCII)
                sb.append(chunk)
                if (chunk.contains('>')) break
            } else {
                Thread.sleep(15L)
            }
        }
        return sb.toString()
    }

    private fun applyPidReading(cur: ObdSnapshot, pid: String, raw: String): ObdSnapshot {
        val json = NativeBridge.obdParseMode01Json(pid, raw) ?: return cur
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return cur
        val v = obj.optDouble("value", Double.NaN)
        if (!v.isFinite()) return cur
        return when (pid.uppercase()) {
            "010C" -> cur.copy(rpm = v.toInt())
            "010D" -> cur.copy(speedKmh = v.toInt())
            "0105" -> cur.copy(coolantC = v.toInt())
            "010B" -> {
                val boostKpa = NativeBridge.obdComputeBoostKpa(v, cur.baroKpa ?: -1.0)
                cur.copy(mapKpa = v, boostKpa = boostKpa, boostPsi = boostKpa * 0.1450377)
            }
            "0133" -> {
                val boostKpa = cur.mapKpa?.let { NativeBridge.obdComputeBoostKpa(it, v) }
                cur.copy(baroKpa = v, boostKpa = boostKpa, boostPsi = boostKpa?.times(0.1450377))
            }
            "0111" -> cur.copy(throttlePct = v)
            "0104" -> cur.copy(engineLoadPct = v)
            "0106" -> cur.copy(stftPct = v)
            "0107" -> cur.copy(ltftPct = v)
            "0142" -> cur.copy(batteryVolts = v)
            "010F" -> cur.copy(intakeTempC = v.toInt())
            "012F" -> cur.copy(fuelLevelPct = v)
            "015C" -> cur.copy(oilTempC = v.toInt())
            "0101" -> cur.copy(
                milOn = obj.optBoolean("milOn", cur.milOn),
                reportedDtcCount = obj.optInt("dtcCount", cur.reportedDtcCount),
            )
            else -> cur
        }
    }

    private fun parseDtcs(raw: String, pending: Boolean): List<ObdDtc> {
        val json = NativeBridge.obdParseDtcsJson(raw, pending)
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<ObdDtc>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                ObdDtc(
                    code = o.optString("code"),
                    category = o.optString("category"),
                    description = o.optString("description"),
                    pending = o.optBoolean("pending", pending),
                ),
            )
        }
        return out
    }
}
