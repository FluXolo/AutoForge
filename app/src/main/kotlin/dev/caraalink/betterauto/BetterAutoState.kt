package dev.caraalink.betterauto

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import dev.caraalink.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

enum class BetterAutoTab { HOME, MUSIC, MAP_TRIP, YOUTUBE, PHONE, NOTIFICATIONS, VITALS }

data class MediaControllerSummary(
    val packageName: String,
    val appName: String,
    val playing: Boolean,
)

data class NowPlayingState(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val appName: String = "",
    val packageName: String = "",
    val playing: Boolean = false,
    val artwork: Bitmap? = null,
    val accentArgb: Int? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val positionUpdatedElapsedMs: Long = 0L,
    val hasSession: Boolean = false,
) {
    fun estimatedPositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        if (!hasSession) return 0L
        val base = positionMs.coerceAtLeast(0L)
        val est = if (playing && positionUpdatedElapsedMs > 0L) {
            base + ((nowElapsedMs - positionUpdatedElapsedMs).coerceAtLeast(0L) * playbackSpeed).toLong()
        } else {
            base
        }
        return if (durationMs > 0L) est.coerceIn(0L, durationMs) else est
    }
}

data class CarNotifItem(
    val key: String,
    val appName: String,
    val packageName: String,
    val sender: String,
    val text: String,
    val timestampMs: Long,
    val canReply: Boolean,
    internal val replyAction: PendingIntent? = null,
    internal val remoteInput: RemoteInput? = null,
)

data class TripGpsState(
    val hasFix: Boolean = false,
    val speedKmh: Float = 0f,
    val maxSpeedKmh: Float = 0f,
    val bearingDeg: Float = 0f,
    val altitudeM: Double = 0.0,
    val distanceMeters: Double = 0.0,
    val startedAtMs: Long = 0L,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val trail: List<Pair<Double, Double>> = emptyList(),
) {
    val elapsedSec: Long
        get() = if (startedAtMs <= 0L) 0L else ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)

    val avgSpeedKmh: Float
        get() {
            val sec = elapsedSec
            if (sec < 5L || distanceMeters < 20.0) return 0f
            return ((distanceMeters / sec.toDouble()) * 3.6).toFloat()
        }

    fun cardinalDirection(): String {
        val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        val idx = (((bearingDeg % 360f) + 360f) % 360f / 45f).roundToInt() % 8
        return dirs[idx]
    }
}

data class QuickDialContact(
    val name: String,
    val number: String,
)

data class PhoneBatteryState(
    val percent: Int = -1,
    val tempC: Float = 0f,
    val charging: Boolean = false,
)

/**
 * In-memory live state hub for AutoForge's optional Built-in BetterAuto Car Cockpit.
 *
 * Inspired by Simone Luconi's BetterAuto (GPL-3.0). All notification and media state
 * stays strictly in RAM while active and is never written to disk logs.
 */
object BetterAutoState {

    private val main = Handler(Looper.getMainLooper())

    private val _activeTab = MutableStateFlow(BetterAutoTab.HOME)
    val activeTab: StateFlow<BetterAutoTab> = _activeTab.asStateFlow()

    private val _nowPlaying = MutableStateFlow(NowPlayingState())
    val nowPlaying: StateFlow<NowPlayingState> = _nowPlaying.asStateFlow()

    private val _mediaSessions = MutableStateFlow<List<MediaControllerSummary>>(emptyList())
    val mediaSessions: StateFlow<List<MediaControllerSummary>> = _mediaSessions.asStateFlow()

    private val _notifications = MutableStateFlow<List<CarNotifItem>>(emptyList())
    val notifications: StateFlow<List<CarNotifItem>> = _notifications.asStateFlow()

    private val _incomingPopup = MutableStateFlow<CarNotifItem?>(null)
    val incomingPopup: StateFlow<CarNotifItem?> = _incomingPopup.asStateFlow()

    private val _trip = MutableStateFlow(TripGpsState())
    val trip: StateFlow<TripGpsState> = _trip.asStateFlow()

    private val _nightOverride = MutableStateFlow<Boolean?>(null)
    val nightOverride: StateFlow<Boolean?> = _nightOverride.asStateFlow()

    private val _privacyMode = MutableStateFlow(false)
    val privacyMode: StateFlow<Boolean> = _privacyMode.asStateFlow()

    private val _quietMode = MutableStateFlow(false)
    val quietMode: StateFlow<Boolean> = _quietMode.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    @Volatile private var activeController: MediaController? = null
    @Volatile private var allControllers: List<MediaController> = emptyList()
    @Volatile private var preferredMediaPkg: String? = null
    @Volatile private var seenNotifKeys: Set<String> = emptySet()
    @Volatile private var notifDismissHook: ((String) -> Unit)? = null
    @Volatile private var activeSessionCount = 0
    @Volatile private var locationManager: LocationManager? = null
    @Volatile private var lastLocation: Location? = null
    private var mediaSessionListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var sessionManager: MediaSessionManager? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            activeController?.let { publishController(it, appContextRef) }
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            activeController?.let { publishController(it, appContextRef) }
        }
    }

    @Volatile private var appContextRef: Context? = null

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val prev = lastLocation
            val speedKmh = if (location.hasSpeed()) (location.speed * 3.6f).coerceAtLeast(0f) else 0f
            val bearing = if (location.hasBearing()) location.bearing else _trip.value.bearingDeg
            val deltaM = if (prev != null && location.accuracy <= 60f) {
                val d = prev.distanceTo(location).toDouble()
                if (d in 1.5..500.0 && (speedKmh >= 1.5f || d >= 5.0)) d else 0.0
            } else {
                0.0
            }
            if (location.accuracy <= 60f) lastLocation = location
            val cur = _trip.value
            val started = if (cur.startedAtMs == 0L) System.currentTimeMillis() else cur.startedAtMs
            val nextTrail = if (cur.trail.isEmpty() || deltaM >= 15.0) {
                (cur.trail + (location.latitude to location.longitude)).takeLast(180)
            } else {
                cur.trail
            }
            _trip.value = cur.copy(
                hasFix = true,
                speedKmh = if (speedKmh < 1.2f) 0f else speedKmh,
                maxSpeedKmh = maxOf(cur.maxSpeedKmh, speedKmh),
                bearingDeg = bearing,
                altitudeM = if (location.hasAltitude()) location.altitude else cur.altitudeM,
                distanceMeters = cur.distanceMeters + deltaM,
                startedAtMs = started,
                latitude = location.latitude,
                longitude = location.longitude,
                trail = nextTrail,
            )
            appContextRef?.let { ctx ->
                BetterAutoNavigator.onLocationUpdate(ctx, location.latitude, location.longitude)
            }
            BetterAutoWeatherCalendar.maybeRefreshWeather(location.latitude, location.longitude)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun selectTab(tab: BetterAutoTab) {
        _activeTab.value = tab
    }

    fun toggleNightOverride(currentlyDark: Boolean) {
        _nightOverride.value = !currentlyDark
    }

    fun setPrivacyMode(context: Context, enabled: Boolean) {
        _privacyMode.value = enabled
        AppSettings.setBetterAutoPrivacyMode(context, enabled)
    }

    fun setQuietMode(context: Context, enabled: Boolean) {
        _quietMode.value = enabled
        AppSettings.setBetterAutoQuietMode(context, enabled)
    }

    fun resetTrip() {
        lastLocation = null
        val cur = _trip.value
        _trip.value = TripGpsState(
            hasFix = cur.hasFix,
            speedKmh = cur.speedKmh,
            bearingDeg = cur.bearingDeg,
            altitudeM = cur.altitudeM,
            startedAtMs = System.currentTimeMillis(),
            latitude = cur.latitude,
            longitude = cur.longitude,
            trail = if (cur.hasFix) listOf(cur.latitude to cur.longitude) else emptyList(),
        )
    }

    fun showBanner(message: String) {
        _statusBanner.value = message
        main.removeCallbacks(clearBannerRunnable)
        main.postDelayed(clearBannerRunnable, 2_800L)
    }

    private val clearBannerRunnable = Runnable { _statusBanner.value = null }
    private val clearPopupRunnable = Runnable { _incomingPopup.value = null }

    fun dismissIncomingPopup() {
        main.removeCallbacks(clearPopupRunnable)
        _incomingPopup.value = null
    }

    internal fun setNotifDismissHook(hook: ((String) -> Unit)?) {
        notifDismissHook = hook
    }

    fun dismissNotification(key: String) {
        notifDismissHook?.invoke(key)
        _notifications.value = _notifications.value.filterNot { it.key == key }
        if (_incomingPopup.value?.key == key) dismissIncomingPopup()
    }

    fun readNotificationAloud(context: Context, item: CarNotifItem) {
        BetterAutoNavigator.ensureInitialized(context)
        BetterAutoNavigator.speakPrompt(context, "${item.sender} says: ${item.text}")
    }

    /** Acquires live GPS + MediaSession observers while a Cockpit display or preview is open. */
    @Synchronized
    fun acquire(context: Context) {
        val app = context.applicationContext
        appContextRef = app
        _privacyMode.value = AppSettings.betterAutoPrivacyMode(app)
        _quietMode.value = AppSettings.betterAutoQuietMode(app)
        activeSessionCount++
        if (activeSessionCount == 1) {
            if (_trip.value.startedAtMs == 0L) {
                _trip.value = _trip.value.copy(startedAtMs = System.currentTimeMillis())
            }
            startMediaObserver(app)
            startGpsObserver(app)
            BetterAutoNavigator.ensureInitialized(app)
            BetterAutoPhoneBook.refreshAsync(app)
            BetterAutoWeatherCalendar.refreshCalendar(app)
            val curTrip = _trip.value
            if (curTrip.hasFix) {
                BetterAutoWeatherCalendar.maybeRefreshWeather(curTrip.latitude, curTrip.longitude)
            }
        }
    }

    @Synchronized
    fun release() {
        activeSessionCount = (activeSessionCount - 1).coerceAtLeast(0)
        if (activeSessionCount == 0) {
            stopMediaObserver()
            stopGpsObserver()
        }
    }

    fun isNotificationAccessGranted(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
        val cn = ComponentName(context, BetterAutoNotificationService::class.java)
        return enabled.contains(cn.flattenToString()) || enabled.contains(cn.flattenToShortString())
    }

    fun openNotificationAccessSettings(context: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun readPhoneBattery(context: Context): PhoneBatteryState {
        val intent = runCatching {
            context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return PhoneBatteryState()
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level >= 0) (level * 100) / scale else -1
        val tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return PhoneBatteryState(pct, tempC, charging)
    }

    // ---- Media Control (works both with MediaSession & universal fallback media keys!) ----

    fun mediaPlayPause(context: Context) {
        val ctrl = activeController
        if (ctrl != null) {
            val state = ctrl.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING) {
                runCatching { ctrl.transportControls.pause() }
            } else {
                runCatching { ctrl.transportControls.play() }
            }
            return
        }
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
    }

    fun mediaNext(context: Context) {
        activeController?.let {
            runCatching { it.transportControls.skipToNext() }
            return
        }
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
    }

    fun mediaPrevious(context: Context) {
        activeController?.let {
            runCatching { it.transportControls.skipToPrevious() }
            return
        }
        dispatchMediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    fun mediaSeekTo(positionMs: Long) {
        activeController?.let { ctrl ->
            runCatching { ctrl.transportControls.seekTo(positionMs.coerceAtLeast(0L)) }
        }
    }

    fun switchMediaApp(context: Context, packageName: String) {
        preferredMediaPkg = packageName
        val match = allControllers.firstOrNull { it.packageName == packageName }
        if (match != null) {
            bindBestController(allControllers, context)
            runCatching { match.transportControls.play() }
        } else {
            launchNavApp(context, packageName)
        }
    }

    fun adjustVolume(context: Context, up: Boolean) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val dir = if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0) }
    }

    private fun dispatchMediaKey(context: Context, keyCode: Int) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val now = SystemClock.uptimeMillis()
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    private fun startMediaObserver(app: Context) {
        if (!isNotificationAccessGranted(app)) return
        runCatching {
            val msm = app.getSystemService(MediaSessionManager::class.java) ?: return
            val cn = ComponentName(app, BetterAutoNotificationService::class.java)
            val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                bindBestController(controllers.orEmpty(), app)
            }
            sessionManager = msm
            mediaSessionListener = listener
            msm.addOnActiveSessionsChangedListener(listener, cn, main)
            bindBestController(msm.getActiveSessions(cn), app)
        }
    }

    private fun stopMediaObserver() {
        runCatching {
            mediaSessionListener?.let { sessionManager?.removeOnActiveSessionsChangedListener(it) }
        }
        mediaSessionListener = null
        sessionManager = null
        runCatching { activeController?.unregisterCallback(controllerCallback) }
        activeController = null
    }

    internal fun bindBestController(controllers: List<MediaController>, context: Context?) {
        allControllers = controllers
        _mediaSessions.value = controllers.map { ctrl ->
            val pkg = ctrl.packageName.orEmpty()
            val label = context?.let { ctx ->
                runCatching {
                    val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
                    ctx.packageManager.getApplicationLabel(ai).toString()
                }.getOrNull()
            } ?: pkg.substringAfterLast('.')
            MediaControllerSummary(
                packageName = pkg,
                appName = label,
                playing = ctrl.playbackState?.state == PlaybackState.STATE_PLAYING,
            )
        }.distinctBy { it.packageName }

        val best = preferredMediaPkg?.let { pref -> controllers.firstOrNull { it.packageName == pref } }
            ?: controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull()
        if (best?.sessionToken != activeController?.sessionToken) {
            runCatching { activeController?.unregisterCallback(controllerCallback) }
            activeController = best
            best?.let { runCatching { it.registerCallback(controllerCallback, main) } }
        }
        if (best != null) {
            publishController(best, context)
        } else {
            _nowPlaying.value = NowPlayingState()
        }
    }

    private fun publishController(ctrl: MediaController, context: Context?) {
        val meta = ctrl.metadata
        val pb = ctrl.playbackState
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty()
        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val art = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        val accentArgb = BetterAutoWeatherCalendar.extractAccentArgb(art)
        val playing = pb?.state == PlaybackState.STATE_PLAYING
        val durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
        val posMs = pb?.position?.coerceAtLeast(0L) ?: 0L
        val speed = pb?.playbackSpeed?.takeIf { it > 0f } ?: 1f
        val updatedAt = pb?.lastPositionUpdateTime?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        val pkg = ctrl.packageName.orEmpty()
        val appName = context?.let { ctx ->
            runCatching {
                val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
                ctx.packageManager.getApplicationLabel(ai).toString()
            }.getOrNull()
        } ?: pkg.substringAfterLast('.')
        _nowPlaying.value = NowPlayingState(
            title = title,
            artist = artist,
            album = album,
            appName = appName,
            packageName = pkg,
            playing = playing,
            artwork = art,
            accentArgb = accentArgb,
            positionMs = posMs,
            durationMs = durationMs,
            playbackSpeed = speed,
            positionUpdatedElapsedMs = updatedAt,
            hasSession = true,
        )
    }

    // ---- Notifications & Quick Replies (RAM-only) ----

    internal fun updateNotifications(items: List<CarNotifItem>) {
        val newest = items.firstOrNull()
        if (activeSessionCount > 0 && !_quietMode.value && newest != null && newest.key !in seenNotifKeys) {
            if (_activeTab.value != BetterAutoTab.NOTIFICATIONS) {
                _incomingPopup.value = newest
                main.removeCallbacks(clearPopupRunnable)
                main.postDelayed(clearPopupRunnable, 6_500L)
            }
        }
        seenNotifKeys = items.map { it.key }.toSet()
        _notifications.value = items
    }

    fun sendQuickReply(context: Context, item: CarNotifItem, replyText: String): Boolean {
        val action = item.replyAction ?: return false
        val remoteInput = item.remoteInput ?: return false
        return runCatching {
            val fillIn = Intent()
            val results = Bundle().apply { putCharSequence(remoteInput.resultKey, replyText) }
            RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillIn, results)
            action.send(context, 0, fillIn)
            showBanner("Sent: $replyText")
            true
        }.getOrDefault(false)
    }

    // ---- Phone Calls & External Navigation Shortcuts ----

    fun dialNumber(context: Context, rawNumber: String): Boolean {
        val cleaned = rawNumber.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        if (cleaned.isBlank()) return false
        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:${Uri.encode(cleaned)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchNavApp(context: Context, packageName: String, geoUri: String? = null): Boolean {
        val intent = if (!geoUri.isNullOrBlank()) {
            Intent(Intent.ACTION_VIEW, Uri.parse(geoUri)).setPackage(packageName)
        } else {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return false
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    // ---- GPS Observer (active ONLY while BetterAuto Cockpit is open) ----

    @SuppressLint("MissingPermission")
    private fun startGpsObserver(app: Context) {
        val fine = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return
        main.post {
            runCatching {
                val lm = app.getSystemService(LocationManager::class.java) ?: return@post
                locationManager = lm
                // Seed initial map center instantly from the freshest last-known fix so the
                // BetterAuto live map renders roads immediately instead of waiting for a cold fix.
                if (!_trip.value.hasFix) {
                    val seeded = lm.getProviders(true)
                        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                        .maxByOrNull { it.time }
                    if (seeded != null && seeded.latitude.isFinite() && seeded.longitude.isFinite()) {
                        val cur = _trip.value
                        _trip.value = cur.copy(
                            hasFix = true,
                            latitude = seeded.latitude,
                            longitude = seeded.longitude,
                            bearingDeg = if (seeded.hasBearing()) seeded.bearing else cur.bearingDeg,
                            altitudeM = if (seeded.hasAltitude()) seeded.altitude else cur.altitudeM,
                            trail = if (cur.trail.isEmpty()) listOf(seeded.latitude to seeded.longitude) else cur.trail,
                        )
                        BetterAutoWeatherCalendar.maybeRefreshWeather(seeded.latitude, seeded.longitude)
                    }
                }
                if (fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 1f, gpsListener, Looper.getMainLooper())
                }
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 4_000L, 10f, gpsListener, Looper.getMainLooper())
                }
            }
        }
    }

    private fun stopGpsObserver() {
        main.post {
            runCatching { locationManager?.removeUpdates(gpsListener) }
            locationManager = null
        }
    }

    /** Parses persisted `Name|Number` lines from [AppSettings.betterAutoFavorites]. */
    fun loadFavorites(context: Context): List<QuickDialContact> =
        AppSettings.betterAutoFavorites(context)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.contains('|') }
            .mapNotNull { line ->
                val idx = line.indexOf('|')
                val name = line.substring(0, idx).trim()
                val num = line.substring(idx + 1).trim()
                if (name.isNotEmpty() && num.isNotEmpty()) QuickDialContact(name, num) else null
            }
            .take(6)
            .toList()

    fun saveFavorites(context: Context, list: List<QuickDialContact>) {
        val serialized = list.take(6).joinToString("\n") { "${it.name.replace("|", "")}|${it.number.replace("|", "")}" }
        AppSettings.setBetterAutoFavorites(context, serialized)
    }

    fun loadQuickReplies(context: Context): List<String> =
        AppSettings.betterAutoQuickReplies(context)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(6)
            .toList()
            .ifEmpty { DEFAULT_QUICK_REPLIES }

    fun saveQuickReplies(context: Context, replies: List<String>) {
        AppSettings.setBetterAutoQuickReplies(context, replies.map { it.trim() }.filter { it.isNotEmpty() }.take(6).joinToString("\n"))
    }

    val DEFAULT_QUICK_REPLIES = listOf(
        "On my way",
        "Driving right now, will call back",
        "Almost there",
        "OK",
    )
}
