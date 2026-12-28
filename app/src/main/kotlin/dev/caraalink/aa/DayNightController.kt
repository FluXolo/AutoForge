package dev.caraalink.aa

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.roundToInt

/**
 * Live Astronomical Solar + Ambient Light Sensor + Car Headlight Day/Night & Auto-Brightness
 * Curve controller.
 *
 * - Runs ONLY during an active car session (zero idle battery drain).
 * - Evaluates solar elevation + Schmitt-trigger lux hysteresis in Rust (`aa-proto::night_mode`).
 * - Applies a 4-second temporal hold on lux flips so passing under trees or streetlights never
 *   flickers Android Auto or the BetterAuto Cockpit theme.
 * - Pushes live `SENSOR_NIGHT_MODE` transitions straight to Android Auto mid-drive AND drives
 *   the smooth anti-glare dimming scrim on the car virtual display.
 */
object DayNightController {

    data class DayNightState(
        val isNight: Boolean = false,
        val dimAlpha: Float = 0f,
        val solarAltitudeDeg: Double = 0.0,
        val ambientLux: Float? = null,
        val source: String = "idle",
    )

    private const val PREFS_NAME = "day_night_cache"
    private const val KEY_PLACE = "last_place_rounded"
    private const val SOLAR_TICK_MS = 30_000L
    private const val LUX_HOLD_MS = 4_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(DayNightState())
    val state: StateFlow<DayNightState> = _state

    @Volatile private var running = false
    @Volatile private var appContext: Context? = null
    @Volatile private var sensorManager: SensorManager? = null
    @Volatile private var lastLux: Float? = null
    @Volatile private var carHeadlightsNight: Boolean? = null
    @Volatile private var pendingLuxTarget: Boolean? = null
    @Volatile private var pendingLuxSinceMs: Long = 0L

    private val lightListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_LIGHT || event.values.isEmpty()) return
            val lux = event.values[0]
            if (!lux.isFinite() || lux < 0f) return
            lastLux = lux
            appContext?.let { evaluateNow(it, fromLuxSensor = true) }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val solarTick = object : Runnable {
        override fun run() {
            if (!running) return
            appContext?.let { evaluateNow(it, fromLuxSensor = false) }
            mainHandler.postDelayed(this, SOLAR_TICK_MS)
        }
    }

    @Synchronized
    fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (running) {
            evaluateNow(app, fromLuxSensor = false)
            return
        }
        running = true
        refreshRememberedPlace(app)
        val sm = app.getSystemService(SensorManager::class.java)
        sensorManager = sm
        val lightSensor = sm?.getDefaultSensor(Sensor.TYPE_LIGHT)
        if (lightSensor != null) {
            runCatching { sm.registerListener(lightListener, lightSensor, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        evaluateNow(app, fromLuxSensor = false)
        mainHandler.removeCallbacks(solarTick)
        mainHandler.postDelayed(solarTick, SOLAR_TICK_MS)
    }

    @Synchronized
    fun stop() {
        running = false
        mainHandler.removeCallbacks(solarTick)
        runCatching { sensorManager?.unregisterListener(lightListener) }
        sensorManager = null
        lastLux = null
        pendingLuxTarget = null
        pendingLuxSinceMs = 0L
        _state.value = DayNightState(isNight = _state.value.isNight, dimAlpha = 0f, source = "idle")
    }

    /** Optional car headlight signal sync (e.g. from car sensor or manual cockpit toggle). */
    fun setCarHeadlightsNight(context: Context, night: Boolean?) {
        carHeadlightsNight = night
        evaluateNow(context.applicationContext, fromLuxSensor = false)
    }

    /** One-shot synchronous evaluation (used by `NightMode.current` & Settings previews). */
    fun evaluateSnapshot(context: Context): DayNightState {
        val app = context.applicationContext
        val pref = AppSettings.nightModePref(app)
        val curveEnabled = AppSettings.autoBrightnessCurve(app)
        val threshold = AppSettings.ambientLuxThreshold(app)
        val place = loadPlace(app)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val nowMs = System.currentTimeMillis()
        val prevNight = _state.value.isNight

        return when (pref) {
            AppSettings.NightModePref.ALWAYS_DARK -> DayNightState(
                isNight = true,
                dimAlpha = if (curveEnabled) 0.28f else 0f,
                ambientLux = lastLux,
                source = "always_dark",
            )
            AppSettings.NightModePref.ALWAYS_LIGHT -> DayNightState(
                isNight = false,
                dimAlpha = 0f,
                ambientLux = lastLux,
                source = "always_light",
            )
            AppSettings.NightModePref.FOLLOW_PHONE -> {
                val dark = (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                DayNightState(
                    isNight = dark,
                    dimAlpha = if (dark && curveEnabled) 0.24f else 0f,
                    ambientLux = lastLux,
                    source = "follow_phone",
                )
            }
            AppSettings.NightModePref.AUTO_SOLAR,
            AppSettings.NightModePref.AUTO_SOLAR_AMBIENT -> {
                val useLux = pref == AppSettings.NightModePref.AUTO_SOLAR_AMBIENT && lastLux != null
                val carNightInt = when (carHeadlightsNight) {
                    false -> 0
                    true -> 1
                    null -> -1
                }
                val json = NativeBridge.evaluateAutoBrightnessJson(
                    hasLatLon = place != null,
                    lat = place?.first ?: 0.0,
                    lon = place?.second ?: 0.0,
                    epochMillis = nowMs,
                    localHour = hour,
                    hasLux = useLux,
                    ambientLux = lastLux ?: 0f,
                    luxThreshold = threshold,
                    carNightState = carNightInt,
                    previousNight = prevNight,
                    curveEnabled = curveEnabled,
                )
                val obj = runCatching { JSONObject(json) }.getOrNull()
                DayNightState(
                    isNight = obj?.optBoolean("isNight", prevNight) ?: prevNight,
                    dimAlpha = obj?.optDouble("dimAlpha", 0.0)?.toFloat() ?: 0f,
                    solarAltitudeDeg = obj?.optDouble("solarAltitudeDeg", 0.0) ?: 0.0,
                    ambientLux = lastLux,
                    source = obj?.optString("source", "solar") ?: "solar",
                )
            }
        }
    }

    fun evaluateNow(context: Context, fromLuxSensor: Boolean) {
        val next = evaluateSnapshot(context)
        val prev = _state.value
        if (fromLuxSensor && next.isNight != prev.isNight &&
            (next.source == "ambient_dark" || next.source == "ambient_bright")
        ) {
            val now = SystemClock.elapsedRealtime()
            if (pendingLuxTarget != next.isNight) {
                pendingLuxTarget = next.isNight
                pendingLuxSinceMs = now
                // Keep dim curve responsive, but hold night-mode theme flip for 4 seconds to avoid shadow flicker.
                _state.value = prev.copy(ambientLux = next.ambientLux, solarAltitudeDeg = next.solarAltitudeDeg)
                return
            }
            if (now - pendingLuxSinceMs < LUX_HOLD_MS) {
                return
            }
        }
        pendingLuxTarget = null
        pendingLuxSinceMs = 0L

        val flipped = next.isNight != prev.isNight
        _state.value = next
        if (flipped) {
            DiagnosticLogger(context, "day-night").log(
                "transition -> isNight=${next.isNight} dim=${next.dimAlpha} src=${next.source} " +
                    "sun=${next.solarAltitudeDeg}deg lux=${next.ambientLux}",
            )
            AaSessionProbe.active?.pushNightMode(next.isNight)
        }
    }

    private fun refreshRememberedPlace(context: Context) {
        val granted = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        val lm = context.getSystemService(LocationManager::class.java) ?: return
        val loc = runCatching {
            lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        }.getOrNull() ?: return
        // Round to 0.1 degree (~10 km): accurate sunset within 1 minute without storing exact location.
        val rLat = (loc.latitude * 10.0).roundToInt() / 10.0
        val rLon = (loc.longitude * 10.0).roundToInt() / 10.0
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PLACE, "$rLat,$rLon")
            .apply()
    }

    private fun loadPlace(context: Context): Pair<Double, Double>? {
        refreshRememberedPlace(context)
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PLACE, null) ?: return null
        val parts = raw.split(',')
        if (parts.size != 2) return null
        val lat = parts[0].toDoubleOrNull() ?: return null
        val lon = parts[1].toDoubleOrNull() ?: return null
        return lat to lon
    }
}
