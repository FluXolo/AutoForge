package dev.caraalink.betterauto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Pure Web Mercator (EPSG:3857) slippy-tile math & HTTPS tile URL builder for
 * AutoForge's built-in BetterAuto Live GPS Road Map.
 *
 * Zero third-party map SDKs, zero API keys, and 100% pure-JVM testable.
 */
object SlippyTileMath {
    const val MIN_ZOOM = 11
    const val MAX_ZOOM = 18
    const val DEFAULT_ZOOM = 16
    private const val MAX_LAT = 85.05112878

    enum class MapStyle(val code: String) {
        DARK("dark"),
        LIGHT("light"),
    }

    /**
     * Converts WGS-84 `[lat, lon]` to fractional slippy-tile coordinates `(x, y)` at [zoom].
     * Each integer `(floor(x), floor(y))` identifies a 256×256 Mercator tile.
     */
    fun latLonToTileFractional(lat: Double, lon: Double, zoom: Int): Pair<Double, Double> {
        val z = zoom.coerceIn(0, 20)
        val n = (1 shl z).toDouble()
        val clampedLat = lat.coerceIn(-MAX_LAT, MAX_LAT)
        val wrappedLon = ((((lon + 180.0) % 360.0) + 360.0) % 360.0) - 180.0
        val latRad = clampedLat * PI / 180.0
        val x = (wrappedLon + 180.0) / 360.0 * n
        val y = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        return x to y.coerceIn(0.0, n - 1e-6)
    }

    /** Inverse Web Mercator conversion (used for pan offsets -> lat/lon). */
    fun tileFractionalToLatLon(tileX: Double, tileY: Double, zoom: Int): Pair<Double, Double> {
        val z = zoom.coerceIn(0, 20)
        val n = (1 shl z).toDouble()
        val lon = tileX / n * 360.0 - 180.0
        val latRad = atan(sinh(PI * (1.0 - 2.0 * tileY / n)))
        val lat = (latRad * 180.0 / PI).coerceIn(-MAX_LAT, MAX_LAT)
        val wrappedLon = ((((lon + 180.0) % 360.0) + 360.0) % 360.0) - 180.0
        return lat to wrappedLon
    }

    fun wrapTileX(x: Int, zoom: Int): Int {
        val n = 1 shl zoom.coerceIn(0, 20)
        return ((x % n) + n) % n
    }

    fun isValidTileY(y: Int, zoom: Int): Boolean {
        val n = 1 shl zoom.coerceIn(0, 20)
        return y in 0 until n
    }

    fun tileKey(style: MapStyle, zoom: Int, x: Int, y: Int): String =
        "${style.code}_${zoom}_${wrapTileX(x, zoom)}_$y"

    /**
     * Primary CARTO automotive basemap URL (HTTPS, `@2x` crisp roads & labels) +
     * OpenStreetMap fallback URL so tiles keep loading even if one CDN hiccups.
     */
    fun tileUrls(style: MapStyle, zoom: Int, x: Int, y: Int): List<String> {
        val z = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val wx = wrapTileX(x, z)
        val sub = arrayOf("a", "b", "c", "d")[(wx + y).and(3)]
        val cartoPath = when (style) {
            MapStyle.DARK -> "dark_all"
            MapStyle.LIGHT -> "rastertiles/voyager"
        }
        return listOf(
            "https://$sub.basemaps.cartocdn.com/$cartoPath/$z/$wx/$y@2x.png",
            "https://tile.openstreetmap.org/$z/$wx/$y.png",
        )
    }

    /** Exact meters-per-pixel at latitude & zoom (for dynamic scale bar / speed math). */
    fun metersPerTile(lat: Double, zoom: Int): Double {
        val n = (1 shl zoom.coerceIn(0, 20)).toDouble()
        val latRad = lat.coerceIn(-MAX_LAT, MAX_LAT) * PI / 180.0
        return (40_075_016.686 * cos(latRad)) / n
    }

    /** Helper confirming latitude clamping math matches inverse projection. */
    @Suppress("unused")
    internal fun mercatorY(lat: Double): Double {
        val rad = lat.coerceIn(-MAX_LAT, MAX_LAT) * PI / 180.0
        return asinh(tan(rad))
    }
}

/**
 * Dual-tier (RAM LruCache + bounded disk cache) asynchronous HTTPS tile loader for
 * BetterAuto Cockpit's Live Road Map.
 *
 * - Runs completely off the main thread on a 3-thread daemon pool.
 * - Never blocks Compose Canvas drawing (returns cached Bitmap immediately or null while fetching).
 * - Automatically caches fetched PNGs in `cacheDir/ba_map_tiles` (capped at 450 files) so
 *   commutes and tunnels keep displaying roads smoothly even when cellular drops.
 * - Enforces HTTPS-only URLs and a 512 KiB per-tile byte cap against malformed responses.
 */
object BetterAutoTileCache {

    private const val MAX_RAM_TILES = 72
    private const val MAX_DISK_FILES = 450
    private const val MAX_TILE_BYTES = 512 * 1024
    private const val CONNECT_TIMEOUT_MS = 4_500
    private const val READ_TIMEOUT_MS = 5_500
    private const val USER_AGENT = "AutoForge-CarCockpit/3.7 (+https://github.com/FluXolo/AutoForge)"

    private val ramCache = LruCache<String, Bitmap>(MAX_RAM_TILES)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failedUntilMs = ConcurrentHashMap<String, Long>()
    private val revCounter = AtomicLong(0L)
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private val _offlineDetected = MutableStateFlow(false)
    val offlineDetected: StateFlow<Boolean> = _offlineDetected.asStateFlow()

    private val executor = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "AF-MapTile").apply { isDaemon = true }
    }

    @Volatile private var lastDiskPruneAtMs = 0L

    /**
     * Returns the tile [Bitmap] immediately if in RAM; otherwise schedules an async
     * disk-then-HTTPS fetch and increments [revision] upon arrival.
     */
    fun getOrFetch(
        context: Context,
        style: SlippyTileMath.MapStyle,
        zoom: Int,
        x: Int,
        y: Int,
    ): Bitmap? {
        if (!SlippyTileMath.isValidTileY(y, zoom)) return null
        val wx = SlippyTileMath.wrapTileX(x, zoom)
        val key = SlippyTileMath.tileKey(style, zoom, wx, y)
        synchronized(ramCache) {
            ramCache.get(key)?.let { if (!it.isRecycled) return it }
        }
        val now = System.currentTimeMillis()
        val retryAfter = failedUntilMs[key]
        if (retryAfter != null && now < retryAfter) return null
        if (!inFlight.add(key)) return null

        val app = context.applicationContext
        executor.execute {
            try {
                val diskFile = File(cacheDir(app), "$key.png")
                val fromDisk = if (diskFile.isFile && diskFile.length() in 100..MAX_TILE_BYTES) {
                    runCatching { BitmapFactory.decodeFile(diskFile.absolutePath) }.getOrNull()
                } else {
                    null
                }
                if (fromDisk != null) {
                    putRam(key, fromDisk)
                    diskFile.setLastModified(System.currentTimeMillis())
                    _offlineDetected.value = false
                    bumpRevision()
                    return@execute
                }

                val urls = SlippyTileMath.tileUrls(style, zoom, wx, y)
                var downloaded: ByteArray? = null
                for (u in urls) {
                    downloaded = fetchHttpsBytes(u)
                    if (downloaded != null) break
                }
                if (downloaded != null) {
                    val bmp = runCatching {
                        BitmapFactory.decodeByteArray(downloaded, 0, downloaded.size)
                    }.getOrNull()
                    if (bmp != null) {
                        putRam(key, bmp)
                        failedUntilMs.remove(key)
                        _offlineDetected.value = false
                        saveDiskAsyncSafe(app, diskFile, downloaded)
                        bumpRevision()
                        return@execute
                    }
                }
                // Brief 15s backoff per tile so offline driving never hammers the network.
                failedUntilMs[key] = System.currentTimeMillis() + 15_000L
                _offlineDetected.value = true
            } finally {
                inFlight.remove(key)
            }
        }
        return null
    }

    private fun putRam(key: String, bmp: Bitmap) {
        synchronized(ramCache) {
            ramCache.put(key, bmp)
        }
    }

    private fun bumpRevision() {
        _revision.value = revCounter.incrementAndGet()
    }

    private fun cacheDir(app: Context): File =
        File(app.cacheDir, "ba_map_tiles").apply { if (!exists()) mkdirs() }

    private fun saveDiskAsyncSafe(app: Context, target: File, bytes: ByteArray) {
        runCatching {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
            val now = System.currentTimeMillis()
            if (now - lastDiskPruneAtMs > 60_000L) {
                lastDiskPruneAtMs = now
                val files = cacheDir(app).listFiles()?.filter { it.isFile } ?: return
                if (files.size > MAX_DISK_FILES) {
                    files.sortedBy { it.lastModified() }
                        .take(files.size - MAX_DISK_FILES + 40)
                        .forEach { it.delete() }
                }
            }
        }
    }

    private fun fetchHttpsBytes(urlStr: String): ByteArray? {
        if (!urlStr.startsWith("https://")) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "image/png,image/*;q=0.8")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(16_384)
                val buf = ByteArray(8_192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_TILE_BYTES) return null
                    out.write(buf, 0, n)
                }
                if (total < 100) null else out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
