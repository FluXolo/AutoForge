package dev.caraalink.diagnostics

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import dev.caraalink.nativebridge.NativeBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in One-Tap Drive Health Report recorder & persistent history store.
 *
 * Samples bitrate, FPS, dropped frames, keyframe requests, reconnects, and thermal headroom
 * inside `CarSession`'s existing 5-second stats tick (zero extra threads), then grades the
 * completed drive via Rust `bridge-core::drive_health` and persists the latest 15 drives.
 */
object DriveHealthStore {

    private const val PREFS_NAME = "drive_health_reports"
    private const val KEY_HISTORY = "reports_v1"
    private const val MAX_HISTORY = 15
    private const val MIN_SAVE_DURATION_SEC = 10L

    data class DriveReport(
        val rawJson: String,
        val carName: String,
        val linkType: String,
        val projectionMode: String,
        val audioMode: String,
        val startedAtMs: Long,
        val endedAtMs: Long,
        val durationSec: Long,
        val framesEncoded: Long,
        val framesSent: Long,
        val framesDropped: Long,
        val dropRatePct: Double,
        val keyframesRequested: Long,
        val aaReconnects: Long,
        val usbReconnects: Long,
        val audioUnderruns: Long,
        val avgKbps: Double,
        val minKbps: Double,
        val maxKbps: Double,
        val stabilityPct: Double,
        val avgFps: Double,
        val startTempC: Double,
        val peakTempC: Double,
        val peakThermalStatus: Int,
        val thermalHeadroom: String,
        val score: Int,
        val grade: String,
        val tip: String,
    )

    private class ActiveDrive(
        var carName: String,
        var linkType: String,
        var projectionMode: String,
        var audioMode: String,
        val startedAtMs: Long,
        val startTempC: Double,
    ) {
        var framesEncoded: Long = 0L
        var framesSent: Long = 0L
        var framesDropped: Long = 0L
        var keyframesRequested: Long = 0L
        var aaReconnects: Long = 0L
        var usbReconnects: Long = 0L
        var audioUnderruns: Long = 0L
        var peakTempC: Double = startTempC
        var peakThermalStatus: Int = 0
        val bitrateSamples = ArrayList<Double>(256)
        val fpsSamples = ArrayList<Double>(256)
    }

    @Volatile private var active: ActiveDrive? = null
    @Volatile private var loaded = false
    private var pendingUsbReconnects: Long = 0L
    private var pendingUsbReconnectAtMs: Long = 0L

    private val _history = MutableStateFlow<List<DriveReport>>(emptyList())
    val history: StateFlow<List<DriveReport>> = _history

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, null) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val parsed = ArrayList<DriveReport>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            parseReport(s)?.let { parsed.add(it) }
        }
        _history.value = parsed
    }

    @Synchronized
    fun beginDrive(
        context: Context,
        carName: String,
        linkType: String,
        projectionMode: String,
        audioMode: String,
    ) {
        ensureLoaded(context)
        val temp = readBatteryTempC(context)
        val therm = readThermalStatus(context)
        val now = System.currentTimeMillis()
        val carriedUsb = if (pendingUsbReconnects > 0L && now - pendingUsbReconnectAtMs <= 60_000L) {
            pendingUsbReconnects
        } else {
            0L
        }
        pendingUsbReconnects = 0L
        pendingUsbReconnectAtMs = 0L
        active = ActiveDrive(
            carName = carName.ifBlank { "Car" },
            linkType = linkType,
            projectionMode = projectionMode,
            audioMode = audioMode,
            startedAtMs = now,
            startTempC = temp,
        ).also {
            it.peakThermalStatus = therm
            it.usbReconnects = carriedUsb
        }
    }

    @Synchronized
    fun updateMetadata(carName: String? = null, projectionMode: String? = null, audioMode: String? = null) {
        val d = active ?: return
        if (!carName.isNullOrBlank()) d.carName = carName
        if (!projectionMode.isNullOrBlank()) d.projectionMode = projectionMode
        if (!audioMode.isNullOrBlank()) d.audioMode = audioMode
    }

    @Synchronized
    fun recordTick(
        context: Context,
        framesEncoded: Long,
        framesSent: Long,
        framesDropped: Long,
        bitrateKbps: Double,
        fps: Double,
        audioUnderruns: Long,
    ) {
        val d = active ?: return
        d.framesEncoded = maxOf(d.framesEncoded, framesEncoded)
        d.framesSent = maxOf(d.framesSent, framesSent)
        d.framesDropped = maxOf(d.framesDropped, framesDropped)
        d.audioUnderruns = maxOf(d.audioUnderruns, audioUnderruns)
        if (bitrateKbps > 0.0 && d.bitrateSamples.size < 1440) {
            d.bitrateSamples.add(bitrateKbps)
        }
        if (fps > 0.0 && d.fpsSamples.size < 1440) {
            d.fpsSamples.add(fps)
        }
        val temp = readBatteryTempC(context)
        if (temp > d.peakTempC) d.peakTempC = temp
        val therm = readThermalStatus(context)
        if (therm > d.peakThermalStatus) d.peakThermalStatus = therm
    }

    @Synchronized
    fun incKeyframes() {
        active?.let { it.keyframesRequested++ }
    }

    @Synchronized
    fun incAaReconnects() {
        active?.let { it.aaReconnects++ }
    }

    @Synchronized
    fun incUsbReconnects() {
        val cur = active
        if (cur != null) {
            cur.usbReconnects++
        } else {
            pendingUsbReconnects++
            pendingUsbReconnectAtMs = System.currentTimeMillis()
        }
    }

    @Synchronized
    fun finishDrive(context: Context): DriveReport? {
        val d = active ?: return null
        active = null
        val endedAt = System.currentTimeMillis()
        val durSec = ((endedAt - d.startedAtMs) / 1_000L).coerceAtLeast(0L)
        if (durSec < MIN_SAVE_DURATION_SEC && d.framesSent < 100L) {
            return null
        }
        val inputJson = JSONObject().apply {
            put("carName", d.carName)
            put("linkType", d.linkType)
            put("projectionMode", d.projectionMode)
            put("audioMode", d.audioMode)
            put("startedAtMs", d.startedAtMs)
            put("endedAtMs", endedAt)
            put("framesEncoded", d.framesEncoded)
            put("framesSent", d.framesSent)
            put("framesDropped", d.framesDropped)
            put("keyframesRequested", d.keyframesRequested)
            put("aaReconnects", d.aaReconnects)
            put("usbReconnects", d.usbReconnects)
            put("audioUnderruns", d.audioUnderruns)
            put("bitrateSamplesKbps", JSONArray(d.bitrateSamples))
            put("fpsSamples", JSONArray(d.fpsSamples))
            put("startTempC", d.startTempC)
            put("peakTempC", d.peakTempC)
            put("peakThermalStatus", d.peakThermalStatus)
        }.toString()

        val reportJson = NativeBridge.evaluateDriveHealthJson(inputJson) ?: return null
        val report = parseReport(reportJson) ?: return null
        val updated = (listOf(report) + _history.value).take(MAX_HISTORY)
        _history.value = updated
        persistHistory(context.applicationContext, updated)
        return report
    }

    @Synchronized
    fun clearHistory(context: Context) {
        _history.value = emptyList()
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_HISTORY)
            .apply()
    }

    fun formatShareText(report: DriveReport): String =
        NativeBridge.formatDriveHealthShareText(report.rawJson)
            ?: "AutoForge Drive Health: Grade ${report.grade} (${report.score}/100) · ${report.carName}"

    fun formatDuration(sec: Long): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return when {
            h > 0 -> "${h}h ${"%02d".format(m)}m"
            m > 0 -> "${m}m ${"%02d".format(s)}s"
            else -> "${s}s"
        }
    }

    private fun persistHistory(app: Context, list: List<DriveReport>) {
        val arr = JSONArray()
        for (r in list) arr.put(r.rawJson)
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HISTORY, arr.toString())
            .apply()
    }

    internal fun parseReport(json: String): DriveReport? = runCatching {
        val o = JSONObject(json)
        DriveReport(
            rawJson = json,
            carName = o.optString("carName", "Car"),
            linkType = o.optString("linkType", "USB Cable"),
            projectionMode = o.optString("projectionMode", "Android Auto"),
            audioMode = o.optString("audioMode", "Default"),
            startedAtMs = o.optLong("startedAtMs", 0L),
            endedAtMs = o.optLong("endedAtMs", 0L),
            durationSec = o.optLong("durationSec", 0L),
            framesEncoded = o.optLong("framesEncoded", 0L),
            framesSent = o.optLong("framesSent", 0L),
            framesDropped = o.optLong("framesDropped", 0L),
            dropRatePct = o.optDouble("dropRatePct", 0.0),
            keyframesRequested = o.optLong("keyframesRequested", 0L),
            aaReconnects = o.optLong("aaReconnects", 0L),
            usbReconnects = o.optLong("usbReconnects", 0L),
            audioUnderruns = o.optLong("audioUnderruns", 0L),
            avgKbps = o.optDouble("avgKbps", 0.0),
            minKbps = o.optDouble("minKbps", 0.0),
            maxKbps = o.optDouble("maxKbps", 0.0),
            stabilityPct = o.optDouble("stabilityPct", 100.0),
            avgFps = o.optDouble("avgFps", 0.0),
            startTempC = o.optDouble("startTempC", 30.0),
            peakTempC = o.optDouble("peakTempC", 30.0),
            peakThermalStatus = o.optInt("peakThermalStatus", 0),
            thermalHeadroom = o.optString("thermalHeadroom", "Cool"),
            score = o.optInt("score", 100),
            grade = o.optString("grade", "A+"),
            tip = o.optString("tip", ""),
        )
    }.getOrNull()

    private fun readBatteryTempC(context: Context): Double = runCatching {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
        tenths / 10.0
    }.getOrDefault(30.0)

    private fun readThermalStatus(context: Context): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0 }
                .getOrDefault(0)
        } else {
            0
        }
}
