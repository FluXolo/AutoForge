package dev.caraalink.settings

import android.content.Context
import dev.caraalink.nativebridge.NativeBridge
import org.json.JSONObject

/**
 * Named snapshots of per-car video/AA settings, serialized and parsed via Rust `bridge-core`.
 */
object CarProfiles {
    private const val PREFS_FILE = "car_profiles"
    private const val ALIAS_FILE = "car_aliases"
    private const val BINDINGS_FILE = "car_profile_bindings"

    private fun store(context: Context) = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
    private fun aliases(context: Context) = context.getSharedPreferences(ALIAS_FILE, Context.MODE_PRIVATE)
    private fun bindings(context: Context) = context.getSharedPreferences(BINDINGS_FILE, Context.MODE_PRIVATE)
    private fun logger(context: Context) = dev.caraalink.diagnostics.DiagnosticLogger(context, "car-profiles")

    fun getCarAlias(context: Context, carId: String): String? =
        aliases(context).getString(carId, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setCarAlias(context: Context, carId: String, alias: String) {
        val clean = alias.trim()
        aliases(context).edit().apply {
            if (clean.isEmpty()) remove(carId) else putString(carId, clean)
        }.apply()
    }

    fun listCarAliases(context: Context): Map<String, String> =
        aliases(context).all.mapNotNull { (k, v) ->
            val s = v?.toString()?.trim()
            if (!s.isNullOrEmpty()) k to s else null
        }.toMap()

    fun resolveDisplayName(
        context: Context,
        carId: String?,
        brand: String?,
        model: String?,
        fallback: String?,
    ): String? {
        if (!carId.isNullOrBlank()) {
            getCarAlias(context, carId)?.let { return it }
        }
        val b = brand?.trim()?.takeIf { it.isNotEmpty() }
        val m = model?.trim()?.takeIf { it.isNotEmpty() }
        val combined = when {
            b != null && m != null -> if (m.lowercase().startsWith(b.lowercase())) m else "$b $m"
            m != null -> m
            b != null -> b
            else -> null
        }
        return combined ?: fallback?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun bindProfileToCar(context: Context, carId: String, profileName: String?) {
        bindings(context).edit().apply {
            if (profileName.isNullOrBlank()) remove(carId) else putString(carId, profileName.trim())
        }.apply()
    }

    fun profileForCar(context: Context, carId: String): String? =
        bindings(context).getString(carId, null)?.takeIf { it.isNotBlank() }

    fun autoApplyForCar(
        context: Context,
        carId: String?,
        displayName: String?,
        btAddress: String? = AppSettings.btAutoConnectAddress(context),
    ): String? {
        val available = listProfiles(context)
        if (available.isEmpty()) return null
        val boundUsb = carId?.let { profileForCar(context, it) }
        val boundBt = btAddress?.takeIf { it.isNotBlank() }?.let { profileForCar(context, "bt:$it") }
        val target = boundUsb?.takeIf { available.contains(it) }
            ?: boundBt?.takeIf { available.contains(it) }
            ?: available.firstOrNull { name ->
                (!displayName.isNullOrBlank() && name.equals(displayName, ignoreCase = true)) ||
                    (!carId.isNullOrBlank() && name.equals(carId, ignoreCase = true))
            }
            ?: return null
        return if (loadProfile(context, target)) target else null
    }

    /** Human-readable summary badge for a saved per-car profile. */
    fun describeProfile(context: Context, name: String): String {
        val raw = store(context).getString(name, null) ?: return ""
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val parts = ArrayList<String>(5)
        val kbps = obj.optString("video_bitrate_kbps", "0").toIntOrNull() ?: 0
        parts.add(if (kbps > 0) "${kbps / 1000} Mbps" else "Auto bitrate")
        val fps = obj.optString("video_frame_rate", "0").toIntOrNull() ?: 0
        parts.add(if (fps > 0) "${fps} fps" else "Match car fps")
        val audio = when (obj.optString("aa_audio_route", "phone_direct")) {
            "lossless_pcm" -> "48kHz PCM"
            "bt_preferred" -> "Car BT"
            "device_only" -> "Device AAC"
            else -> "Phone Direct"
        }
        parts.add(if (obj.optBoolean("shizuku_audio_router", false)) "$audio+Router" else audio)
        val ui = when (obj.optString("projection_mode", "android_auto")) {
            "betterauto_cockpit" -> "BetterAuto Cockpit"
            "betterauto_app" -> "BetterAuto App"
            else -> "Android Auto"
        }
        parts.add(ui)
        val night = when (obj.optString("night_mode_pref", "auto_solar_ambient")) {
            "auto_solar_ambient" -> "Solar+Lux"
            "auto_solar" -> "Solar"
            "always_dark" -> "Dark"
            "always_light" -> "Light"
            else -> "Phone Theme"
        }
        parts.add(night)
        return parts.joinToString(" · ")
    }

    fun listProfiles(context: Context): List<String> =
        store(context).all.keys.sorted()

    fun saveProfile(context: Context, name: String) {
        if (name.isBlank()) return
        val defaults = PreferenceManagerCompat.default(context)
        val rawMap = JSONObject().apply {
            // Seed all 19 profile keys with effective values so switching between profiles
            // always restores default settings cleanly instead of leaving previous overrides stuck.
            put("car_orientation", defaults.getString("car_orientation", "auto") ?: "auto")
            put("video_resolution_mode", defaults.getString("video_resolution_mode", "auto") ?: "auto")
            put("video_resolution_custom_width", defaults.getString("video_resolution_custom_width", "") ?: "")
            put("video_resolution_custom_height", defaults.getString("video_resolution_custom_height", "") ?: "")
            put("video_frame_rate", AppSettings.frameRate(context).toString())
            put("video_bitrate_kbps", AppSettings.videoBitrateKbps(context).toString())
            put("video_dpi_auto", AppSettings.videoDpiAuto(context))
            put("video_dpi_manual", AppSettings.manualVideoDpi(context).toString())
            put("aa_fill_mode", if (AppSettings.aaFillMode(context) == AppSettings.AaFillMode.FILL) "fill" else "fit")
            put(
                "aa_audio_route",
                when (AppSettings.aaAudioRoute(context)) {
                    AppSettings.AaAudioRoute.LOSSLESS_PCM -> "lossless_pcm"
                    AppSettings.AaAudioRoute.BT_PREFERRED -> "bt_preferred"
                    AppSettings.AaAudioRoute.DEVICE_ONLY -> "device_only"
                    AppSettings.AaAudioRoute.PHONE_DIRECT -> "phone_direct"
                },
            )
            put(
                "projection_mode",
                when (AppSettings.projectionMode(context)) {
                    AppSettings.ProjectionMode.BETTERAUTO_COCKPIT -> "betterauto_cockpit"
                    AppSettings.ProjectionMode.BETTERAUTO_APP -> "betterauto_app"
                    AppSettings.ProjectionMode.ANDROID_AUTO -> "android_auto"
                },
            )
            put("shizuku_audio_router", AppSettings.shizukuAudioRouter(context))
            put(
                "night_mode_pref",
                when (AppSettings.nightModePref(context)) {
                    AppSettings.NightModePref.AUTO_SOLAR_AMBIENT -> "auto_solar_ambient"
                    AppSettings.NightModePref.AUTO_SOLAR -> "auto_solar"
                    AppSettings.NightModePref.FOLLOW_PHONE -> "follow_phone"
                    AppSettings.NightModePref.ALWAYS_DARK -> "always_dark"
                    AppSettings.NightModePref.ALWAYS_LIGHT -> "always_light"
                },
            )
            put("auto_brightness_curve", AppSettings.autoBrightnessCurve(context))
            put("ambient_lux_threshold", AppSettings.ambientLuxThreshold(context).toInt().toString())
            put("adaptive_bitrate", AppSettings.adaptiveBitrate(context))
            put("h264_high_profile", AppSettings.h264HighProfile(context))
            put("video_downscale_720p", AppSettings.videoDownscale720p(context))
            put("aa_auto_crop", AppSettings.aaAutoCrop(context))
        }
        val snapshot = NativeBridge.carProfilesSnapshotFromJson(rawMap.toString()) ?: return
        store(context).edit().putString(name.trim(), snapshot).apply()
        logger(context).log("saved profile '${name.trim()}': $snapshot")
    }

    /** Returns false if [name] isn't a saved profile. */
    fun loadProfile(context: Context, name: String): Boolean {
        val json = store(context).getString(name, null) ?: return false
        val parsed = NativeBridge.carProfilesParseSnapshot(json) ?: return false
        val snapshot = JSONObject(parsed)
        val defaults = PreferenceManagerCompat.default(context)
        val editor = defaults.edit()
        val keys = snapshot.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (val value = snapshot.get(key)) {
                is Boolean -> editor.putBoolean(key, value)
                else -> editor.putString(key, value.toString())
            }
        }
        editor.apply()
        logger(context).log("loaded profile '$name': $snapshot")
        return true
    }

    fun deleteProfile(context: Context, name: String) {
        store(context).edit().remove(name).apply()
        logger(context).log("deleted profile '$name'")
    }
}

private object PreferenceManagerCompat {
    fun default(context: Context) = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
}
