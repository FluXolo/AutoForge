package dev.caraalink.betterauto

import android.content.Context
import android.location.Geocoder
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class NavDestination(
    val name: String,
    val address: String? = null,
    val lat: Double,
    val lon: Double,
)

data class NavPlaceResult(
    val destination: NavDestination,
    val distanceMeters: Double? = null,
)

enum class ManeuverKind {
    START,
    STRAIGHT,
    SLIGHT_RIGHT,
    RIGHT,
    SHARP_RIGHT,
    SLIGHT_LEFT,
    LEFT,
    SHARP_LEFT,
    UTURN,
    ROUNDABOUT,
    MERGE,
    ARRIVE,
}

data class NavManeuver(
    val kind: ManeuverKind,
    val instruction: String,
    val streetName: String,
    val lengthMeters: Double,
    val durationSec: Double,
    val beginShapeIndex: Int,
    val endShapeIndex: Int,
)

data class ActiveNavRoute(
    val destination: NavDestination,
    val points: List<Pair<Double, Double>>,
    val maneuvers: List<NavManeuver>,
    val totalDistanceMeters: Double,
    val totalDurationSec: Double,
    val providerName: String,
)

data class NavProgressState(
    val active: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val route: ActiveNavRoute? = null,
    val currentManeuverIndex: Int = 0,
    val distanceToTurnMeters: Double = 0.0,
    val remainingDistanceMeters: Double = 0.0,
    val remainingDurationSec: Double = 0.0,
    val voiceMuted: Boolean = false,
    val rerouting: Boolean = false,
) {
    val currentManeuver: NavManeuver?
        get() = route?.maneuvers?.getOrNull(currentManeuverIndex)

    val nextManeuver: NavManeuver?
        get() = route?.maneuvers?.getOrNull(currentManeuverIndex + 1)
}

/**
 * Pure-JVM navigation math, polyline decoders (Valhalla 6-digit & OSRM 5-digit),
 * Photon place-search parser, and Valhalla / OSRM turn-by-turn response parsers.
 */
object BetterAutoNavMath {

    private const val EARTH_RADIUS_M = 6_371_000.0

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val rLat1 = lat1 * PI / 180.0
        val rLat2 = lat2 * PI / 180.0
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(rLat1) * cos(rLat2) * sin(dLon / 2.0) * sin(dLon / 2.0)
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    /** Decodes Google/Valhalla encoded polyline (`precision = 6` for Valhalla, `5` for OSRM). */
    fun decodePolyline(encoded: String, precision: Int = 6): List<Pair<Double, Double>> {
        if (encoded.isEmpty()) return emptyList()
        var factor = 1.0
        repeat(precision.coerceIn(1, 7)) { factor *= 10.0 }
        val result = ArrayList<Pair<Double, Double>>(encoded.length / 4)
        var index = 0
        var lat = 0L
        var lon = 0L
        while (index < encoded.length) {
            var shift = 0
            var acc = 0L
            while (index < encoded.length) {
                val b = encoded[index++].code - 63
                acc = acc or ((b and 0x1f).toLong() shl shift)
                shift += 5
                if (b < 0x20) break
            }
            val dLat = if ((acc and 1L) != 0L) (acc shr 1).inv() else (acc shr 1)
            lat += dLat

            shift = 0
            acc = 0L
            while (index < encoded.length) {
                val b = encoded[index++].code - 63
                acc = acc or ((b and 0x1f).toLong() shl shift)
                shift += 5
                if (b < 0x20) break
            }
            val dLon = if ((acc and 1L) != 0L) (acc shr 1).inv() else (acc shr 1)
            lon += dLon

            val latDeg = lat / factor
            val lonDeg = lon / factor
            if (latDeg in -90.0..90.0 && lonDeg in -180.0..180.0) {
                result.add(latDeg to lonDeg)
            }
        }
        return result
    }

    /** Parses Photon (Komoot / OpenStreetMap) GeoJSON search response. */
    fun parsePhotonResponse(jsonText: String): List<NavDestination> {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val features = root.optJSONArray("features") ?: return emptyList()
        val out = ArrayList<NavDestination>(features.length())
        for (i in 0 until features.length()) {
            val f = features.optJSONObject(i) ?: continue
            val props = f.optJSONObject("properties") ?: continue
            val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            if (coords.length() < 2) continue
            val lon = coords.optDouble(0, Double.NaN)
            val lat = coords.optDouble(1, Double.NaN)
            if (!lat.isFinite() || !lon.isFinite()) continue
            val street = listOf(props.optString("street"), props.optString("housenumber"))
                .filter { it.isNotBlank() }.joinToString(" ")
            val city = props.optString("city")
                .ifBlank { props.optString("town") }
                .ifBlank { props.optString("village") }
                .ifBlank { props.optString("state") }
            val name = props.optString("name")
                .ifBlank { street }
                .ifBlank { city }
            if (name.isBlank()) continue
            val addr = listOf(
                street.takeIf { it.isNotBlank() && it != name },
                city.takeIf { it.isNotBlank() && it != name },
                props.optString("country").takeIf { it.isNotBlank() && it != name },
            ).filterNotNull().joinToString(", ").ifBlank { null }
            out.add(NavDestination(name = name, address = addr, lat = lat, lon = lon))
        }
        return out
    }

    /** Parses Valhalla `/route` JSON response into an [ActiveNavRoute]. */
    fun parseValhallaRoute(jsonText: String, destination: NavDestination): ActiveNavRoute? {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val trip = root.optJSONObject("trip") ?: return null
        val legs = trip.optJSONArray("legs") ?: return null
        if (legs.length() == 0) return null
        val leg = legs.optJSONObject(0) ?: return null
        val shape = leg.optString("shape")
        val points = decodePolyline(shape, precision = 6)
        if (points.size < 2) return null

        val summary = trip.optJSONObject("summary")
        val unitsFactor = if (trip.optString("units", "kilometers").startsWith("mi")) 1609.344 else 1000.0
        val totalDist = (summary?.optDouble("length", 0.0) ?: 0.0) * unitsFactor
        val totalTime = summary?.optDouble("time", 0.0) ?: 0.0

        val rawManeuvers = leg.optJSONArray("maneuvers") ?: JSONArray()
        val maneuvers = ArrayList<NavManeuver>(rawManeuvers.length())
        for (i in 0 until rawManeuvers.length()) {
            val m = rawManeuvers.optJSONObject(i) ?: continue
            val type = m.optInt("type", 8)
            val instruction = m.optString("instruction").ifBlank { "Continue" }
            val streets = m.optJSONArray("street_names")
            val streetName = if (streets != null && streets.length() > 0) streets.optString(0) else ""
            val lenM = m.optDouble("length", 0.0) * unitsFactor
            val durS = m.optDouble("time", 0.0)
            val beginIdx = m.optInt("begin_shape_index", 0).coerceIn(0, points.lastIndex)
            val endIdx = m.optInt("end_shape_index", beginIdx).coerceIn(beginIdx, points.lastIndex)
            maneuvers.add(
                NavManeuver(
                    kind = mapValhallaManeuver(type),
                    instruction = instruction,
                    streetName = streetName,
                    lengthMeters = lenM,
                    durationSec = durS,
                    beginShapeIndex = beginIdx,
                    endShapeIndex = endIdx,
                ),
            )
        }
        return ActiveNavRoute(
            destination = destination,
            points = points,
            maneuvers = maneuvers,
            totalDistanceMeters = totalDist,
            totalDurationSec = totalTime,
            providerName = "Valhalla OSM",
        )
    }

    /** Parses OSRM `/route/v1/driving/...` JSON response as an automatic fallback. */
    fun parseOsrmRoute(jsonText: String, destination: NavDestination): ActiveNavRoute? {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val routes = root.optJSONArray("routes") ?: return null
        if (routes.length() == 0) return null
        val r = routes.optJSONObject(0) ?: return null
        val points = decodePolyline(r.optString("geometry"), precision = 5)
        if (points.size < 2) return null

        val totalDist = r.optDouble("distance", 0.0)
        val totalTime = r.optDouble("duration", 0.0)
        val legs = r.optJSONArray("legs")
        val steps = legs?.optJSONObject(0)?.optJSONArray("steps") ?: JSONArray()
        val maneuvers = ArrayList<NavManeuver>(steps.length())
        for (i in 0 until steps.length()) {
            val st = steps.optJSONObject(i) ?: continue
            val man = st.optJSONObject("maneuver") ?: continue
            val mType = man.optString("type")
            val modifier = man.optString("modifier")
            val name = st.optString("name")
            val loc = man.optJSONArray("location")
            val idx = if (loc != null && loc.length() >= 2) {
                nearestPointIndex(points, loc.optDouble(1), loc.optDouble(0)).first
            } else {
                0
            }
            val kind = mapOsrmManeuver(mType, modifier)
            val instruction = buildOsrmInstruction(kind, name)
            maneuvers.add(
                NavManeuver(
                    kind = kind,
                    instruction = instruction,
                    streetName = name,
                    lengthMeters = st.optDouble("distance", 0.0),
                    durationSec = st.optDouble("duration", 0.0),
                    beginShapeIndex = idx,
                    endShapeIndex = idx,
                ),
            )
        }
        return ActiveNavRoute(
            destination = destination,
            points = points,
            maneuvers = maneuvers,
            totalDistanceMeters = totalDist,
            totalDurationSec = totalTime,
            providerName = "OSRM OSM",
        )
    }

    fun nearestPointIndex(
        points: List<Pair<Double, Double>>,
        lat: Double,
        lon: Double,
    ): Pair<Int, Double> {
        var bestIdx = 0
        var bestDist = Double.MAX_VALUE
        for (i in points.indices) {
            val d = haversineMeters(lat, lon, points[i].first, points[i].second)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx to bestDist
    }

    fun distanceAlongPolyline(points: List<Pair<Double, Double>>, fromIdx: Int, toIdx: Int): Double {
        if (points.size < 2) return 0.0
        val start = fromIdx.coerceIn(0, points.lastIndex)
        val end = toIdx.coerceIn(start, points.lastIndex)
        var sum = 0.0
        for (i in start until end) {
            sum += haversineMeters(points[i].first, points[i].second, points[i + 1].first, points[i + 1].second)
        }
        return sum
    }

    fun formatDistance(meters: Double, useMph: Boolean): String {
        val m = meters.coerceAtLeast(0.0)
        return if (useMph) {
            val feet = m * 3.28084
            val miles = m / 1609.344
            when {
                miles >= 10.0 -> String.format(Locale.getDefault(), "%.0f mi", miles)
                miles >= 0.2 -> String.format(Locale.getDefault(), "%.1f mi", miles)
                else -> "${((feet / 50.0).roundToInt() * 50).coerceAtLeast(50)} ft"
            }
        } else {
            when {
                m >= 10_000.0 -> String.format(Locale.getDefault(), "%.0f km", m / 1000.0)
                m >= 1_000.0 -> String.format(Locale.getDefault(), "%.1f km", m / 1000.0)
                m >= 100.0 -> "${((m / 50.0).roundToInt() * 50)} m"
                else -> "${((m / 10.0).roundToInt() * 10).coerceAtLeast(10)} m"
            }
        }
    }

    fun formatDuration(seconds: Double): String {
        val totalMin = (seconds / 60.0).roundToInt().coerceAtLeast(1)
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h > 0) "${h}h ${m}m" else "$m min"
    }

    private fun mapValhallaManeuver(type: Int): ManeuverKind = when (type) {
        1, 2, 3 -> ManeuverKind.START
        4, 5, 6 -> ManeuverKind.ARRIVE
        9, 18, 20 -> ManeuverKind.SLIGHT_RIGHT
        10, 21 -> ManeuverKind.RIGHT
        11 -> ManeuverKind.SHARP_RIGHT
        12, 13 -> ManeuverKind.UTURN
        14 -> ManeuverKind.SHARP_LEFT
        15, 22 -> ManeuverKind.LEFT
        16, 19, 23 -> ManeuverKind.SLIGHT_LEFT
        25, 26, 27 -> ManeuverKind.ROUNDABOUT
        24 -> ManeuverKind.MERGE
        else -> ManeuverKind.STRAIGHT
    }

    private fun mapOsrmManeuver(type: String, modifier: String): ManeuverKind = when {
        type == "depart" -> ManeuverKind.START
        type == "arrive" -> ManeuverKind.ARRIVE
        type == "roundabout" || type == "rotary" -> ManeuverKind.ROUNDABOUT
        type == "merge" -> ManeuverKind.MERGE
        modifier.contains("uturn") -> ManeuverKind.UTURN
        modifier == "sharp right" -> ManeuverKind.SHARP_RIGHT
        modifier == "right" -> ManeuverKind.RIGHT
        modifier == "slight right" -> ManeuverKind.SLIGHT_RIGHT
        modifier == "sharp left" -> ManeuverKind.SHARP_LEFT
        modifier == "left" -> ManeuverKind.LEFT
        modifier == "slight left" -> ManeuverKind.SLIGHT_LEFT
        else -> ManeuverKind.STRAIGHT
    }

    private fun buildOsrmInstruction(kind: ManeuverKind, street: String): String {
        val onto = if (street.isNotBlank()) " onto $street" else ""
        return when (kind) {
            ManeuverKind.START -> "Head out$onto"
            ManeuverKind.ARRIVE -> "Arrive at destination"
            ManeuverKind.LEFT -> "Turn left$onto"
            ManeuverKind.SLIGHT_LEFT -> "Keep left$onto"
            ManeuverKind.SHARP_LEFT -> "Turn sharp left$onto"
            ManeuverKind.RIGHT -> "Turn right$onto"
            ManeuverKind.SLIGHT_RIGHT -> "Keep right$onto"
            ManeuverKind.SHARP_RIGHT -> "Turn sharp right$onto"
            ManeuverKind.UTURN -> "Make a U-turn$onto"
            ManeuverKind.ROUNDABOUT -> "Take the roundabout$onto"
            ManeuverKind.MERGE -> "Merge$onto"
            ManeuverKind.STRAIGHT -> "Continue straight$onto"
        }
    }
}

/**
 * Turn-by-turn navigation controller for BetterAuto Cockpit (Photon search + Valhalla/OSRM
 * routing + TTS voice guidance + off-route auto-reroute + saved Home/Work/Recent destinations).
 */
object BetterAutoNavigator {

    private const val PHOTON_URL = "https://photon.komoot.io/api"
    private const val VALHALLA_URL = "https://valhalla1.openstreetmap.de/route"
    private const val OSRM_URL = "https://router.project-osrm.org/route/v1/driving"
    private const val USER_AGENT = "AutoForge-CarCockpit/3.8 (+https://github.com/FluXolo/AutoForge)"
    private const val OFF_ROUTE_METERS = 95.0
    private const val REROUTE_COOLDOWN_MS = 12_000L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AF-BetterAutoNav").apply { isDaemon = true }
    }

    private val _state = MutableStateFlow(NavProgressState())
    val state: StateFlow<NavProgressState> = _state.asStateFlow()

    private val _searchResults = MutableStateFlow<List<NavPlaceResult>>(emptyList())
    val searchResults: StateFlow<List<NavPlaceResult>> = _searchResults.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var lastAnnouncedStepKey = ""
    @Volatile private var lastRerouteMs = 0L
    @Volatile private var offRouteSinceMs = 0L

    fun ensureInitialized(context: Context) {
        val app = context.applicationContext
        _state.value = _state.value.copy(voiceMuted = !AppSettings.betterAutoNavVoice(app))
        if (tts == null) {
            runCatching {
                tts = TextToSpeech(app) { status ->
                    ttsReady = status == TextToSpeech.SUCCESS
                    if (ttsReady) {
                        runCatching { tts?.language = Locale.getDefault() }
                    }
                }
            }
        }
    }

    fun toggleVoiceMute(context: Context) {
        val nextMuted = !_state.value.voiceMuted
        _state.value = _state.value.copy(voiceMuted = nextMuted)
        AppSettings.setBetterAutoNavVoice(context, !nextMuted)
    }

    fun clearSearch() {
        _searchResults.value = emptyList()
        _searching.value = false
    }

    fun searchPlaces(context: Context, query: String, biasLat: Double?, biasLon: Double?) {
        val q = query.trim()
        if (q.isEmpty()) {
            clearSearch()
            return
        }
        val app = context.applicationContext
        _searching.value = true
        executor.execute {
            try {
                // Check saved Home / Work shortcuts first
                val saved = loadSavedPlaces(app).filter { it.name.contains(q, ignoreCase = true) }
                val remote = fetchPhoton(q, biasLat, biasLon).ifEmpty {
                    fetchAndroidGeocoder(app, q)
                }
                val combined = (saved + remote)
                    .distinctBy { "${it.name.lowercase()}_${(it.lat * 1000).roundToInt()}_${(it.lon * 1000).roundToInt()}" }
                    .take(8)
                    .map { dest ->
                        val d = if (biasLat != null && biasLon != null) {
                            BetterAutoNavMath.haversineMeters(biasLat, biasLon, dest.lat, dest.lon)
                        } else {
                            null
                        }
                        NavPlaceResult(dest, d)
                    }
                _searchResults.value = combined
            } catch (_: Throwable) {
                _searchResults.value = emptyList()
            } finally {
                _searching.value = false
            }
        }
    }

    fun startNavigation(
        context: Context,
        fromLat: Double,
        fromLon: Double,
        destination: NavDestination,
    ) {
        val app = context.applicationContext
        ensureInitialized(app)
        saveRecentPlace(app, destination)
        lastAnnouncedStepKey = ""
        offRouteSinceMs = 0L
        _state.value = _state.value.copy(
            active = true,
            loading = true,
            error = null,
            rerouting = false,
        )
        executor.execute {
            val route = requestRoute(fromLat, fromLon, destination, AppSettings.betterAutoUseMph(app))
            if (route == null) {
                _state.value = _state.value.copy(
                    active = false,
                    loading = false,
                    error = "Route unavailable — check internet connection",
                )
                BetterAutoState.showBanner("Could not calculate route")
                return@execute
            }
            val firstStep = route.maneuvers.firstOrNull()
            _state.value = _state.value.copy(
                active = true,
                loading = false,
                error = null,
                route = route,
                currentManeuverIndex = 0,
                distanceToTurnMeters = firstStep?.lengthMeters ?: route.totalDistanceMeters,
                remainingDistanceMeters = route.totalDistanceMeters,
                remainingDurationSec = route.totalDurationSec,
                rerouting = false,
            )
            val useMph = AppSettings.betterAutoUseMph(app)
            val distText = BetterAutoNavMath.formatDistance(route.totalDistanceMeters, useMph)
            val etaText = BetterAutoNavMath.formatDuration(route.totalDurationSec)
            speakPrompt(app, "Starting navigation to ${destination.name}, $distText, about $etaText.")
            BetterAutoState.showBanner("Route ready · $distText ($etaText)")
        }
    }

    fun stopNavigation() {
        lastAnnouncedStepKey = ""
        offRouteSinceMs = 0L
        _state.value = NavProgressState(voiceMuted = _state.value.voiceMuted)
        runCatching { tts?.stop() }
    }

    /** Updates active route progress from live GPS coordinates. */
    fun onLocationUpdate(context: Context, lat: Double, lon: Double) {
        val cur = _state.value
        val route = cur.route ?: return
        if (!cur.active || cur.loading) return

        val (nearestIdx, offRouteDist) = BetterAutoNavMath.nearestPointIndex(route.points, lat, lon)
        val now = System.currentTimeMillis()
        if (offRouteDist > OFF_ROUTE_METERS) {
            if (offRouteSinceMs == 0L) offRouteSinceMs = now
            if (now - offRouteSinceMs >= 5_000L && now - lastRerouteMs >= REROUTE_COOLDOWN_MS && !cur.rerouting) {
                lastRerouteMs = now
                offRouteSinceMs = 0L
                _state.value = cur.copy(rerouting = true)
                speakPrompt(context, "Rerouting.")
                startNavigation(context, lat, lon, route.destination)
                return
            }
        } else {
            offRouteSinceMs = 0L
        }

        // Advance maneuver index to the maneuver covering or immediately ahead of nearestIdx
        var manIdx = cur.currentManeuverIndex.coerceIn(0, (route.maneuvers.size - 1).coerceAtLeast(0))
        while (manIdx + 1 < route.maneuvers.size && nearestIdx >= route.maneuvers[manIdx + 1].beginShapeIndex) {
            manIdx++
        }
        val activeMan = route.maneuvers.getOrNull(manIdx)
        val nextMan = route.maneuvers.getOrNull(manIdx + 1)
        val targetShapeIdx = nextMan?.beginShapeIndex ?: route.points.lastIndex
        val distToTurn = BetterAutoNavMath.distanceAlongPolyline(route.points, nearestIdx, targetShapeIdx)
        val remDist = BetterAutoNavMath.distanceAlongPolyline(route.points, nearestIdx, route.points.lastIndex)
        val ratio = if (route.totalDistanceMeters > 1.0) (remDist / route.totalDistanceMeters).coerceIn(0.0, 1.0) else 0.0
        val remDur = route.totalDurationSec * ratio

        if (remDist <= 30.0) {
            speakPrompt(context, "You have arrived at ${route.destination.name}.")
            BetterAutoState.showBanner("Arrived at ${route.destination.name}")
            stopNavigation()
            return
        }

        _state.value = cur.copy(
            currentManeuverIndex = manIdx,
            distanceToTurnMeters = distToTurn,
            remainingDistanceMeters = remDist,
            remainingDurationSec = remDur,
        )

        val upcoming = nextMan ?: activeMan ?: return
        val bucket = when {
            distToTurn <= 45.0 -> "now"
            distToTurn <= 180.0 -> "150m"
            distToTurn <= 520.0 -> "500m"
            else -> return
        }
        val key = "${manIdx}_$bucket"
        if (key != lastAnnouncedStepKey) {
            lastAnnouncedStepKey = key
            val useMph = AppSettings.betterAutoUseMph(context)
            val prompt = if (bucket == "now") {
                upcoming.instruction
            } else {
                "In ${BetterAutoNavMath.formatDistance(distToTurn, useMph)}, ${upcoming.instruction}"
            }
            speakPrompt(context, prompt)
        }
    }

    fun speakPrompt(context: Context, text: String) {
        if (_state.value.voiceMuted || text.isBlank()) return
        val engine = tts ?: return
        if (!ttsReady) return
        val am = context.applicationContext.getSystemService(AudioManager::class.java)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        runCatching { engine.setAudioAttributes(attrs) }
        var focusReq: AudioFocusRequest? = null
        if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .build()
            runCatching { am.requestAudioFocus(focusReq) }
        }
        runCatching { engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nav_${System.currentTimeMillis()}") }
        if (am != null && focusReq != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusReq
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                { runCatching { am.abandonAudioFocusRequest(req) } },
                4_500L,
            )
        }
    }

    // ---- Saved & Recent Destinations ----

    fun loadSavedPlaces(context: Context): List<NavDestination> =
        deserializePlaces(AppSettings.betterAutoSavedPlaces(context))

    fun saveNamedPlace(context: Context, place: NavDestination) {
        val list = loadSavedPlaces(context)
            .filterNot { it.name.equals(place.name, ignoreCase = true) }
            .toMutableList()
        list.add(0, place)
        AppSettings.setBetterAutoSavedPlaces(context, serializePlaces(list.take(6)))
    }

    fun loadRecentPlaces(context: Context): List<NavDestination> =
        deserializePlaces(AppSettings.betterAutoRecentPlaces(context))

    private fun saveRecentPlace(context: Context, place: NavDestination) {
        val list = loadRecentPlaces(context)
            .filterNot { it.name.equals(place.name, ignoreCase = true) }
            .toMutableList()
        list.add(0, place)
        AppSettings.setBetterAutoRecentPlaces(context, serializePlaces(list.take(8)))
    }

    internal fun serializePlaces(places: List<NavDestination>): String =
        places.joinToString("\n") { p ->
            val safeName = p.name.replace("|", " ").replace("\n", " ")
            val safeAddr = (p.address ?: "").replace("|", " ").replace("\n", " ")
            "$safeName|$safeAddr|${p.lat}|${p.lon}"
        }

    internal fun deserializePlaces(raw: String): List<NavDestination> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size < 4) return@mapNotNull null
                val lat = parts[2].toDoubleOrNull() ?: return@mapNotNull null
                val lon = parts[3].toDoubleOrNull() ?: return@mapNotNull null
                if (!lat.isFinite() || !lon.isFinite()) return@mapNotNull null
                NavDestination(
                    name = parts[0].ifBlank { return@mapNotNull null },
                    address = parts[1].ifBlank { null },
                    lat = lat,
                    lon = lon,
                )
            }
            .toList()

    // ---- HTTP Transport (Photon / Valhalla / OSRM) ----

    private fun fetchPhoton(query: String, lat: Double?, lon: Double?): List<NavDestination> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val bias = if (lat != null && lon != null && lat.isFinite() && lon.isFinite()) {
            String.format(Locale.US, "&lat=%.5f&lon=%.5f", lat, lon)
        } else {
            ""
        }
        val body = httpGet("$PHOTON_URL?q=$encoded&limit=8$bias") ?: return emptyList()
        return BetterAutoNavMath.parsePhotonResponse(body)
    }

    @Suppress("DEPRECATION")
    private fun fetchAndroidGeocoder(context: Context, query: String): List<NavDestination> = runCatching {
        if (!Geocoder.isPresent()) return emptyList()
        Geocoder(context, Locale.getDefault()).getFromLocationName(query, 6).orEmpty().mapNotNull { a ->
            val name = a.featureName ?: a.thoroughfare ?: a.locality ?: return@mapNotNull null
            val addr = (0..a.maxAddressLineIndex).mapNotNull { a.getAddressLine(it) }.joinToString(", ").ifBlank { null }
            NavDestination(name = name, address = addr, lat = a.latitude, lon = a.longitude)
        }
    }.getOrDefault(emptyList())

    private fun requestRoute(
        fromLat: Double,
        fromLon: Double,
        destination: NavDestination,
        useMph: Boolean,
    ): ActiveNavRoute? {
        // 1. Primary: Valhalla (FOSSGIS OpenStreetMap — same engine as upstream BetterAuto)
        val payload = JSONObject().apply {
            put(
                "locations",
                JSONArray().apply {
                    put(JSONObject().put("lat", fromLat).put("lon", fromLon))
                    put(JSONObject().put("lat", destination.lat).put("lon", destination.lon))
                },
            )
            put("costing", "auto")
            put("units", if (useMph) "miles" else "kilometers")
            put("language", Locale.getDefault().language.ifBlank { "en-US" })
        }.toString()
        val valhallaJson = httpPostJson(VALHALLA_URL, payload)
        if (valhallaJson != null) {
            BetterAutoNavMath.parseValhallaRoute(valhallaJson, destination)?.let { return it }
        }
        // 2. Automatic fallback: OSRM public driving router
        val osrmUrl = String.format(
            Locale.US,
            "%s/%.6f,%.6f;%.6f,%.6f?overview=full&steps=true&geometries=polyline",
            OSRM_URL, fromLon, fromLat, destination.lon, destination.lat,
        )
        val osrmJson = httpGet(osrmUrl) ?: return null
        return BetterAutoNavMath.parseOsrmRoute(osrmJson, destination)
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 8_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return null
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpPostJson(urlStr: String, jsonBody: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val bytes = jsonBody.toByteArray(Charsets.UTF_8)
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 6_000
                readTimeout = 10_000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { it.write(bytes) }
            if (conn.responseCode !in 200..299) return null
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
