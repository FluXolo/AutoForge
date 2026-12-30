package dev.caraalink.betterauto

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

data class CarWeatherState(
    val available: Boolean = false,
    val tempC: Double = 0.0,
    val weatherCode: Int = 0,
    val conditionText: String = "",
    val isDay: Boolean = true,
    val fetchedAtMs: Long = 0L,
) {
    fun formattedTemp(useImperial: Boolean): String {
        if (!available) return "--"
        return if (useImperial) {
            "${(tempC * 9.0 / 5.0 + 32.0).roundToInt()}°F"
        } else {
            "${tempC.roundToInt()}°C"
        }
    }
}

data class CarCalendarEvent(
    val id: Long,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val location: String?,
    val allDay: Boolean,
)

/**
 * Live weather (free Open-Meteo HTTPS API, zero API key), device Calendar Agenda reader
 * (opt-in `READ_CALENDAR`), and fast dynamic album-art color extraction for BetterAuto Cockpit.
 */
object BetterAutoWeatherCalendar {

    private const val OPEN_METEO_URL = "https://api.open-meteo.com/v1/forecast"
    private const val WEATHER_REFRESH_MS = 20 * 60_000L
    private const val USER_AGENT = "AutoForge-CarCockpit/3.8 (+https://github.com/FluXolo/AutoForge)"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AF-WeatherCal").apply { isDaemon = true }
    }

    private val _weather = MutableStateFlow(CarWeatherState())
    val weather: StateFlow<CarWeatherState> = _weather.asStateFlow()

    private val _events = MutableStateFlow<List<CarCalendarEvent>>(emptyList())
    val events: StateFlow<List<CarCalendarEvent>> = _events.asStateFlow()

    @Volatile private var weatherFetching = false
    @Volatile private var lastWeatherLat = Double.NaN
    @Volatile private var lastWeatherLon = Double.NaN

    fun maybeRefreshWeather(lat: Double, lon: Double) {
        if (!lat.isFinite() || !lon.isFinite()) return
        val cur = _weather.value
        val now = System.currentTimeMillis()
        val movedFar = !lastWeatherLat.isFinite() ||
            BetterAutoNavMath.haversineMeters(lastWeatherLat, lastWeatherLon, lat, lon) > 10_000.0
        if (cur.available && !movedFar && now - cur.fetchedAtMs < WEATHER_REFRESH_MS) return
        if (weatherFetching) return
        weatherFetching = true
        executor.execute {
            try {
                val url = String.format(
                    Locale.US,
                    "%s?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code,is_day",
                    OPEN_METEO_URL, lat, lon,
                )
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                        parseOpenMeteo(body)?.let {
                            lastWeatherLat = lat
                            lastWeatherLon = lon
                            _weather.value = it
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
            } finally {
                weatherFetching = false
            }
        }
    }

    internal fun parseOpenMeteo(jsonText: String): CarWeatherState? {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val cur = root.optJSONObject("current") ?: return null
        val temp = cur.optDouble("temperature_2m", Double.NaN)
        if (!temp.isFinite()) return null
        val code = cur.optInt("weather_code", 0)
        val isDay = cur.optInt("is_day", 1) != 0
        return CarWeatherState(
            available = true,
            tempC = temp,
            weatherCode = code,
            conditionText = wmoDescription(code),
            isDay = isDay,
            fetchedAtMs = System.currentTimeMillis(),
        )
    }

    fun wmoDescription(code: Int): String = when (code) {
        0 -> "Clear"
        1, 2 -> "Partly cloudy"
        3 -> "Overcast"
        45, 48 -> "Fog"
        51, 53, 55, 56, 57 -> "Drizzle"
        61, 63, 65, 66, 67, 80, 81, 82 -> "Rain"
        71, 73, 75, 77, 85, 86 -> "Snow"
        95, 96, 99 -> "Thunderstorm"
        else -> "Fair"
    }

    fun hasCalendarPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    fun refreshCalendar(context: Context) {
        val app = context.applicationContext
        if (!hasCalendarPermission(app)) {
            _events.value = emptyList()
            return
        }
        executor.execute {
            val loaded = runCatching { queryUpcomingEvents(app) }.getOrDefault(emptyList())
            _events.value = loaded
        }
    }

    private fun queryUpcomingEvents(context: Context): List<CarCalendarEvent> {
        val now = System.currentTimeMillis()
        val endWindow = now + 36L * 60L * 60L * 1000L
        val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(builder, now - 15L * 60L * 1000L)
        ContentUris.appendId(builder, endWindow)
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ALL_DAY,
        )
        val out = ArrayList<CarCalendarEvent>()
        context.contentResolver.query(
            builder.build(),
            projection,
            null,
            null,
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { c ->
            while (c.moveToNext() && out.size < 6) {
                val title = c.getString(1)?.trim().orEmpty()
                if (title.isEmpty()) continue
                out.add(
                    CarCalendarEvent(
                        id = c.getLong(0),
                        title = title,
                        startMs = c.getLong(2),
                        endMs = c.getLong(3),
                        location = c.getString(4)?.trim()?.takeIf { it.isNotEmpty() },
                        allDay = c.getInt(5) != 0,
                    ),
                )
            }
        }
        return out
    }

    /**
     * Fast zero-dependency dominant vibrant accent color extractor from album artwork
     * (inspired by upstream BetterAuto's album-tinted Music screen).
     */
    fun extractAccentArgb(bitmap: Bitmap?): Int? {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        return runCatching {
            val scaled = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
            val hsv = FloatArray(3)
            var bestScore = -1f
            var bestColor: Int? = null
            for (y in 0 until scaled.height) {
                for (x in 0 until scaled.width) {
                    val px = scaled.getPixel(x, y)
                    if (Color.alpha(px) < 200) continue
                    Color.colorToHSV(px, hsv)
                    val sat = hsv[1]
                    val value = hsv[2]
                    if (value < 0.22f || value > 0.96f) continue
                    val score = sat * 2.2f + (1f - kotlin.math.abs(value - 0.62f))
                    if (score > bestScore) {
                        bestScore = score
                        // Gently normalize luminance so text contrast stays clean
                        hsv[1] = sat.coerceIn(0.45f, 0.90f)
                        hsv[2] = value.coerceIn(0.50f, 0.85f)
                        bestColor = Color.HSVToColor(hsv)
                    }
                }
            }
            if (scaled !== bitmap) scaled.recycle()
            bestColor
        }.getOrNull()
    }
}
