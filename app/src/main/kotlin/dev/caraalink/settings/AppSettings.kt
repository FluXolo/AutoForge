package dev.caraalink.settings

import dev.caraalink.wireless.RememberedCar
import android.content.Context
import androidx.preference.PreferenceManager

/**
 * Typed reads over the preferences declared in res/xml/root_preferences.xml.
 * Nothing in the capture/protocol pipeline consumes these yet — they're wired
 * up as that code lands (see claude/roadmap.md Phase 2/3). Keys here must
 * stay in sync with root_preferences.xml.
 */
object AppSettings {

    enum class ResolutionMode { AUTO, CUSTOM }
    enum class UsbRoleOverride { AUTO, FORCE_ACCESSORY, FORCE_HOST }
    enum class AaAudioRoute { BT_PREFERRED, DEVICE_ONLY, PHONE_DIRECT, LOSSLESS_PCM }
    enum class CarOrientation { AUTO, LANDSCAPE, PORTRAIT }
    enum class AaFillMode { FIT, FILL }
    enum class NightModePref { AUTO_SOLAR_AMBIENT, AUTO_SOLAR, FOLLOW_PHONE, ALWAYS_DARK, ALWAYS_LIGHT }
    enum class WirelessMode { QDLINK_WIFI, CARBITLINK_P2P }
    enum class DeviceRole { NORMAL, POCKET_PHONE, CAR_DONGLE }
    enum class WifiBandPref { AUTO_5GHZ, BAND_5GHZ, BAND_2GHZ }
    enum class ProjectionMode { ANDROID_AUTO, BETTERAUTO_COCKPIT, BETTERAUTO_APP }

    private fun prefs(context: Context) =
        PreferenceManager.getDefaultSharedPreferences(context)

    fun setupComplete(context: Context): Boolean = prefs(context).getBoolean("setup_complete", false)
    fun setSetupComplete(context: Context, value: Boolean) = prefs(context).edit().putBoolean("setup_complete", value).apply()
    fun devModeConfirmed(context: Context): Boolean = prefs(context).getBoolean("dev_mode_confirmed", false)
    fun setDevModeConfirmed(context: Context, value: Boolean) = prefs(context).edit().putBoolean("dev_mode_confirmed", value).apply()
    fun carConnectedOnce(context: Context): Boolean = prefs(context).getBoolean("car_connected_once", false)
    fun setCarConnectedOnce(context: Context) = prefs(context).edit().putBoolean("car_connected_once", true).apply()

    fun shizukuAutoStart(context: Context): Boolean = prefs(context).getBoolean("shizuku_auto_start", false)
    fun setShizukuAutoStart(context: Context, value: Boolean) = prefs(context).edit().putBoolean("shizuku_auto_start", value).apply()

    /**
     * When true (default in v3.5.0), Shizuku NEVER opens Android Auto Settings or taps on display 0;
     * it only uses direct `am` commands or the invisible off-screen Virtual Display worker.
     */
    fun shizukuSilentOnly(context: Context): Boolean = prefs(context).getBoolean("shizuku_silent_only", true)
    fun setShizukuSilentOnly(context: Context, value: Boolean) = prefs(context).edit().putBoolean("shizuku_silent_only", value).apply()

    /** Optional Car Interface mode (default: Google Android Auto). */
    fun projectionMode(context: Context): ProjectionMode =
        when (prefs(context).getString("projection_mode", "android_auto")) {
            "betterauto_cockpit" -> ProjectionMode.BETTERAUTO_COCKPIT
            "betterauto_app" -> ProjectionMode.BETTERAUTO_APP
            else -> ProjectionMode.ANDROID_AUTO
        }
    fun setProjectionMode(context: Context, mode: ProjectionMode) {
        val v = when (mode) {
            ProjectionMode.ANDROID_AUTO -> "android_auto"
            ProjectionMode.BETTERAUTO_COCKPIT -> "betterauto_cockpit"
            ProjectionMode.BETTERAUTO_APP -> "betterauto_app"
        }
        prefs(context).edit().putString("projection_mode", v).apply()
    }

    fun betterAutoUseMph(context: Context): Boolean = prefs(context).getBoolean("ba_use_mph", false)
    fun setBetterAutoUseMph(context: Context, value: Boolean) = prefs(context).edit().putBoolean("ba_use_mph", value).apply()

    fun betterAutoPrivacyMode(context: Context): Boolean = prefs(context).getBoolean("ba_privacy_mode", false)
    fun setBetterAutoPrivacyMode(context: Context, value: Boolean) = prefs(context).edit().putBoolean("ba_privacy_mode", value).apply()

    fun betterAutoQuietMode(context: Context): Boolean = prefs(context).getBoolean("ba_quiet_mode", false)
    fun setBetterAutoQuietMode(context: Context, value: Boolean) = prefs(context).edit().putBoolean("ba_quiet_mode", value).apply()

    fun betterAutoQuickReplies(context: Context): String = prefs(context).getString("ba_quick_replies", "") ?: ""
    fun setBetterAutoQuickReplies(context: Context, value: String) = prefs(context).edit().putString("ba_quick_replies", value).apply()

    fun betterAutoFavorites(context: Context): String = prefs(context).getString("ba_favorites", "") ?: ""
    fun setBetterAutoFavorites(context: Context, value: String) = prefs(context).edit().putString("ba_favorites", value).apply()

    fun betterAutoNavVoice(context: Context): Boolean = prefs(context).getBoolean("ba_nav_voice", true)
    fun setBetterAutoNavVoice(context: Context, value: Boolean) = prefs(context).edit().putBoolean("ba_nav_voice", value).apply()

    fun betterAutoHomeWidgets(context: Context): String =
        prefs(context).getString("ba_home_widgets", "map,music,notifications,weather") ?: "map,music,notifications,weather"
    fun setBetterAutoHomeWidgets(context: Context, csv: String) =
        prefs(context).edit().putString("ba_home_widgets", csv).apply()

    fun betterAutoSavedPlaces(context: Context): String = prefs(context).getString("ba_saved_places", "") ?: ""
    fun setBetterAutoSavedPlaces(context: Context, value: String) = prefs(context).edit().putString("ba_saved_places", value).apply()

    fun betterAutoRecentPlaces(context: Context): String = prefs(context).getString("ba_recent_places", "") ?: ""
    fun setBetterAutoRecentPlaces(context: Context, value: String) = prefs(context).edit().putString("ba_recent_places", value).apply()

    fun betterAutoYouTubeBgAudio(context: Context): Boolean = prefs(context).getBoolean("ba_yt_bg_audio", true)
    fun setBetterAutoYouTubeBgAudio(context: Context, value: Boolean) = prefs(context).edit().putBoolean("ba_yt_bg_audio", value).apply()

    fun betterAutoYouTubeSoftwareLayer(context: Context): Boolean = prefs(context).getBoolean("ba_yt_sw_layer", false)
    fun setBetterAutoYouTubeSoftwareLayer(context: Context, value: Boolean) = prefs(context).edit().putBoolean("ba_yt_sw_layer", value).apply()

    fun betterAutoYouTubeStartSection(context: Context): String =
        prefs(context).getString("ba_yt_start_section", "home") ?: "home"
    fun setBetterAutoYouTubeStartSection(context: Context, section: String) =
        prefs(context).edit().putString("ba_yt_start_section", section).apply()

    /** Automatically pause Android Power Saving Mode while connected to the car (via Shizuku) and restore afterward. */
    fun autoPausePowerSave(context: Context): Boolean = prefs(context).getBoolean("auto_pause_power_save", true)
    fun setAutoPausePowerSave(context: Context, value: Boolean) = prefs(context).edit().putBoolean("auto_pause_power_save", value).apply()

    fun carStartupMessage(context: Context): String = prefs(context).getString("car_startup_message", "") ?: ""
    fun setCarStartupMessage(context: Context, value: String) = prefs(context).edit().putString("car_startup_message", value).apply()

    fun autoMinimizeOnStream(context: Context): Boolean = prefs(context).getBoolean("auto_minimize_on_stream", true)
    fun setAutoMinimizeOnStream(context: Context, value: Boolean) = prefs(context).edit().putBoolean("auto_minimize_on_stream", value).apply()

    fun wirelessCar(context: Context): RememberedCar? {
        val p = prefs(context)
        val address = p.getString("wireless_car_address", null) ?: return null
        return RememberedCar(p.getString("wireless_car_name", null) ?: address, address)
    }

    fun setWirelessCar(context: Context, car: RememberedCar?) = prefs(context).edit()
        .putString("wireless_car_name", car?.name).putString("wireless_car_address", car?.address).apply()

    fun resolutionMode(context: Context): ResolutionMode =
        when (prefs(context).getString("video_resolution_mode", "auto")) {
            "custom" -> ResolutionMode.CUSTOM
            else -> ResolutionMode.AUTO
        }

    /** Only meaningful when [resolutionMode] is CUSTOM; null falls back to AUTO behavior. */
    fun customResolution(context: Context): Pair<Int, Int>? {
        val w = prefs(context).getString("video_resolution_custom_width", null)?.toIntOrNull()
        val h = prefs(context).getString("video_resolution_custom_height", null)?.toIntOrNull()
        return if (w != null && h != null) w to h else null
    }

    /**
     * Shape of the actual head unit panel -- picks which AA resolution set
     * is valid. Defaults to AUTO, which goes by what the car itself reported
     * in its `CONFIG_CAPTURE` ([dev.caraalink.link.CarScreenInfo]); the
     * manual landscape/portrait options stay for when that hasn't happened
     * yet (e.g. the on-phone preview before ever connecting to a car) or the
     * car is wrong/unavailable.
     */
    fun carOrientation(context: Context): CarOrientation =
        when (prefs(context).getString("car_orientation", "auto")) {
            "landscape" -> CarOrientation.LANDSCAPE
            "portrait" -> CarOrientation.PORTRAIT
            else -> CarOrientation.AUTO
        }

    fun frameRate(context: Context): Int =
        prefs(context).getString("video_frame_rate", "0")?.toIntOrNull() ?: 0
    fun setFrameRate(context: Context, fps: Int) =
        prefs(context).edit().putString("video_frame_rate", fps.toString()).apply()

    fun videoBitrateKbps(context: Context): Int =
        prefs(context).getString("video_bitrate_kbps", "0")?.toIntOrNull() ?: 0
    fun setVideoBitrateKbps(context: Context, kbps: Int) =
        prefs(context).edit().putString("video_bitrate_kbps", kbps.toString()).apply()

    /**
     * Auto-detect replicates the exact formula CarDisplay.attach() already
     * uses for the car's own virtual display -- scaled off the video's own
     * [width]x[height], not the phone's screen density (that sized the car
     * home screen correctly; the phone's own density has nothing to do with
     * how big things render on the car's panel). Manual is a straight AA
     * `density` value.
     */
    fun videoDpi(context: Context, width: Int, height: Int): Int {
        if (videoDpiAuto(context)) {
            return dev.caraalink.nativebridge.NativeBridge.videoDpiAuto(width, height)
        }
        return manualVideoDpi(context)
    }

    /** True if the auto-DPI formula is in use; false means a manual value was set. */
    fun videoDpiAuto(context: Context): Boolean = prefs(context).getBoolean("video_dpi_auto", true)

    fun manualVideoDpi(context: Context): Int =
        prefs(context).getString("video_dpi_manual", "160")?.toIntOrNull() ?: 160

    fun audioSampleRateHz(context: Context): Int =
        prefs(context).getString("audio_sample_rate", "48000")?.toIntOrNull() ?: 48000

    fun audioStereo(context: Context): Boolean =
        prefs(context).getBoolean("audio_stereo", true)

    fun autoReconnectUsb(context: Context): Boolean =
        prefs(context).getBoolean("auto_reconnect_usb", true)

    /** Debug-only. USB role is CONFIRMED (phone = accessory) — see claude/roadmap.md. */
    fun usbRoleOverride(context: Context): UsbRoleOverride =
        when (prefs(context).getString("usb_role_override", "auto")) {
            "accessory" -> UsbRoleOverride.FORCE_ACCESSORY
            "host" -> UsbRoleOverride.FORCE_HOST
            else -> UsbRoleOverride.AUTO
        }

    fun verboseLogging(context: Context): Boolean =
        prefs(context).getBoolean("debug_verbose_logging", false)

    fun debugOverlay(context: Context): Boolean =
        prefs(context).getBoolean("debug_overlay", false)

    fun autoSaveCrashLog(context: Context): Boolean =
        prefs(context).getBoolean("auto_save_crash_log", true)

    /**
     * When on (default), `AaServiceDiscovery.configFromSettings()` computes
     * `width_margin`/`height_margin` automatically from the car's real
     * reported screen size (CarScreenInfo) vs. the chosen AA resolution's
     * aspect ratio, instead of leaving it at 0 (plain letterbox/pillarbox)
     * or requiring a manually-typed debug value. The per-side-vs-total
     * semantics of the wire field are still unconfirmed (claude/roadmap.md)
     * -- turn this off if a live test shows the crop going the wrong way.
     */
    fun aaAutoCrop(context: Context): Boolean =
        prefs(context).getBoolean("aa_auto_crop", true)

    /**
     * Separate from Custom resolution (which is an exact owner-typed WxH):
     * a one-tap "send AA a smaller frame" toggle. AA's own adaptive bitrate
     * is out of our control (confirmed: no bitrate field in its
     * VideoConfiguration proto at all -- see AaServiceDiscovery docs), so
     * the one lever left for blockiness is fewer pixels per frame at the
     * same bitrate. Only applies to the plain auto-resolution path --
     * Custom resolution still wins outright when it's set.
     */
    fun videoDownscale720p(context: Context): Boolean =
        prefs(context).getBoolean("video_downscale_720p", false)

    /**
     * AA only offers 9 fixed resolutions (see AaServiceDiscovery), none of
     * which matches CarbitLink's own 2.67:1 panel (confirmed: 1920x720) --
     * so AA's video can never exactly fill that screen no matter which of
     * the 9 is picked. FIT (default) letterboxes/pillarboxes so nothing is
     * ever cropped; FILL scales up to cover the whole panel at the cost of
     * clipping some of AA's UI off the top/bottom or sides.
     */
    fun aaFillMode(context: Context): AaFillMode =
        when (prefs(context).getString("aa_fill_mode", "fit")) {
            "fill" -> AaFillMode.FILL
            else -> AaFillMode.FIT
        }

    fun aaAudioRoute(context: Context): AaAudioRoute =
        when (prefs(context).getString("aa_audio_route", "phone_direct")) {
            "lossless_pcm" -> AaAudioRoute.LOSSLESS_PCM
            "device_only" -> AaAudioRoute.DEVICE_ONLY
            "bt_preferred" -> AaAudioRoute.BT_PREFERRED
            else -> AaAudioRoute.PHONE_DIRECT
        }
    fun setAaAudioRoute(context: Context, route: AaAudioRoute) {
        val v = when (route) {
            AaAudioRoute.LOSSLESS_PCM -> "lossless_pcm"
            AaAudioRoute.DEVICE_ONLY -> "device_only"
            AaAudioRoute.BT_PREFERRED -> "bt_preferred"
            AaAudioRoute.PHONE_DIRECT -> "phone_direct"
        }
        prefs(context).edit().putString("aa_audio_route", v).apply()
    }

    /** Optional Shizuku Lossless 48 kHz PCM AudioPolicy Router (captures media apps at fixed full-scale volume). */
    fun shizukuAudioRouter(context: Context): Boolean =
        prefs(context).getBoolean("shizuku_audio_router", false)
    fun setShizukuAudioRouter(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("shizuku_audio_router", value).apply()

    fun shizukuAudioIncludeNav(context: Context): Boolean =
        prefs(context).getBoolean("shizuku_audio_include_nav", true)
    fun setShizukuAudioIncludeNav(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("shizuku_audio_include_nav", value).apply()

    fun shizukuAudioOutputTarget(context: Context): dev.caraalink.audio.ShizukuAudioRouter.OutputTarget =
        when (prefs(context).getString("shizuku_audio_output_target", "auto_car")) {
            "usb_or_aux" -> dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.USB_OR_AUX
            "bt_a2dp" -> dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.BLUETOOTH_A2DP
            "system_default" -> dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.SYSTEM_DEFAULT
            else -> dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.AUTO_CAR
        }
    fun setShizukuAudioOutputTarget(
        context: Context,
        target: dev.caraalink.audio.ShizukuAudioRouter.OutputTarget,
    ) {
        val v = when (target) {
            dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.USB_OR_AUX -> "usb_or_aux"
            dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.BLUETOOTH_A2DP -> "bt_a2dp"
            dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.SYSTEM_DEFAULT -> "system_default"
            dev.caraalink.audio.ShizukuAudioRouter.OutputTarget.AUTO_CAR -> "auto_car"
        }
        prefs(context).edit().putString("shizuku_audio_output_target", v).apply()
    }

    /** Optional ELM327 Bluetooth OBD-II telemetry & fault code reader settings. */
    fun obdDeviceName(context: Context): String? =
        prefs(context).getString("obd_device_name", null)?.takeIf { it.isNotBlank() }
    fun obdDeviceAddress(context: Context): String? =
        prefs(context).getString("obd_device_address", null)?.takeIf { it.isNotBlank() }
    fun setObdDevice(context: Context, name: String?, address: String?) {
        prefs(context).edit()
            .putString("obd_device_name", name)
            .putString("obd_device_address", address)
            .apply()
    }
    fun obdAutoConnect(context: Context): Boolean =
        prefs(context).getBoolean("obd_auto_connect", false)
    fun setObdAutoConnect(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("obd_auto_connect", value).apply()
    fun obdAaOverlay(context: Context): Boolean =
        prefs(context).getBoolean("obd_aa_overlay", true)
    fun setObdAaOverlay(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("obd_aa_overlay", value).apply()

    /** Standard Wireless Android Auto Bluetooth RFCOMM responder on Spare Phone (Car Dongle). */
    fun dongleNativeWirelessAa(context: Context): Boolean =
        prefs(context).getBoolean("dongle_native_wireless_aa", true)
    fun setDongleNativeWirelessAa(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("dongle_native_wireless_aa", value).apply()

    /** Smooth solar + ambient anti-glare dimming curve for car displays. */
    fun autoBrightnessCurve(context: Context): Boolean =
        prefs(context).getBoolean("auto_brightness_curve", true)
    fun setAutoBrightnessCurve(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("auto_brightness_curve", value).apply()

    fun ambientLuxThreshold(context: Context): Float =
        prefs(context).getString("ambient_lux_threshold", "25")?.toFloatOrNull()?.coerceIn(5f, 200f) ?: 25f
    fun setAmbientLuxThreshold(context: Context, lux: Float) =
        prefs(context).edit().putString("ambient_lux_threshold", lux.toInt().toString()).apply()

    fun updateAutoCheck(context: Context): Boolean =
        prefs(context).getBoolean("update_auto_check", true)

    fun bypassDrivingLock(context: Context): Boolean =
        prefs(context).getBoolean("bypass_driving_lock", true)
    fun setBypassDrivingLock(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("bypass_driving_lock", value).apply()

    fun nightModePref(context: Context): NightModePref =
        when (prefs(context).getString("night_mode_pref", "auto_solar_ambient")) {
            "auto_solar" -> NightModePref.AUTO_SOLAR
            "follow_phone" -> NightModePref.FOLLOW_PHONE
            "always_dark" -> NightModePref.ALWAYS_DARK
            "always_light" -> NightModePref.ALWAYS_LIGHT
            else -> NightModePref.AUTO_SOLAR_AMBIENT
        }
    fun setNightModePref(context: Context, mode: NightModePref) {
        val v = when (mode) {
            NightModePref.AUTO_SOLAR_AMBIENT -> "auto_solar_ambient"
            NightModePref.AUTO_SOLAR -> "auto_solar"
            NightModePref.FOLLOW_PHONE -> "follow_phone"
            NightModePref.ALWAYS_DARK -> "always_dark"
            NightModePref.ALWAYS_LIGHT -> "always_light"
        }
        prefs(context).edit().putString("night_mode_pref", v).apply()
    }

    fun adaptiveBitrate(context: Context): Boolean =
        prefs(context).getBoolean("adaptive_bitrate", true)
    fun setAdaptiveBitrate(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("adaptive_bitrate", value).apply()

    fun h264HighProfile(context: Context): Boolean =
        prefs(context).getBoolean("h264_high_profile", false)
    fun setH264HighProfile(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("h264_high_profile", value).apply()

    fun btAutoConnectEnabled(context: Context): Boolean =
        prefs(context).getBoolean("bt_auto_connect_enabled", false)
    fun setBtAutoConnectEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("bt_auto_connect_enabled", value).apply()

    fun btAutoConnectAddress(context: Context): String? =
        prefs(context).getString("bt_auto_connect_address", null)?.takeIf { it.isNotBlank() }
    fun btAutoConnectName(context: Context): String? =
        prefs(context).getString("bt_auto_connect_name", null)?.takeIf { it.isNotBlank() }
    fun setBtAutoConnectDevice(context: Context, name: String?, address: String?) {
        prefs(context).edit()
            .putString("bt_auto_connect_name", name)
            .putString("bt_auto_connect_address", address)
            .apply()
    }

    fun autoApplyCarProfile(context: Context): Boolean =
        prefs(context).getBoolean("auto_apply_car_profile", true)
    fun setAutoApplyCarProfile(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("auto_apply_car_profile", value).apply()

    fun showHomeLiveStats(context: Context): Boolean =
        prefs(context).getBoolean("show_home_live_stats", true)
    fun setShowHomeLiveStats(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("show_home_live_stats", value).apply()

    fun wirelessMode(context: Context): WirelessMode =
        when (prefs(context).getString("wireless_mode", "carbitlink_p2p")) {
            "qdlink_wifi" -> WirelessMode.QDLINK_WIFI
            else -> WirelessMode.CARBITLINK_P2P
        }
    fun setWirelessMode(context: Context, mode: WirelessMode) {
        val v = if (mode == WirelessMode.QDLINK_WIFI) "qdlink_wifi" else "carbitlink_p2p"
        prefs(context).edit().putString("wireless_mode", v).apply()
    }

    fun deviceRole(context: Context): DeviceRole =
        when (prefs(context).getString("device_role", "normal")) {
            "pocket_phone" -> DeviceRole.POCKET_PHONE
            "car_dongle" -> DeviceRole.CAR_DONGLE
            else -> DeviceRole.NORMAL
        }
    fun setDeviceRole(context: Context, role: DeviceRole) {
        val v = when (role) {
            DeviceRole.NORMAL -> "normal"
            DeviceRole.POCKET_PHONE -> "pocket_phone"
            DeviceRole.CAR_DONGLE -> "car_dongle"
        }
        prefs(context).edit().putString("device_role", v).apply()
    }

    fun relayPin(context: Context): String {
        val p = prefs(context)
        val existing = p.getString("relay_pin", null)?.trim()
        if (!existing.isNullOrEmpty()) return existing
        val generated = (1000..9999).random().toString()
        p.edit().putString("relay_pin", generated).apply()
        return generated
    }
    fun setRelayPin(context: Context, pin: String) =
        prefs(context).edit().putString("relay_pin", pin.trim()).apply()
    fun regenerateRelayPin(context: Context): String {
        val generated = (1000..9999).random().toString()
        setRelayPin(context, generated)
        return generated
    }

    fun relaySavedHostIp(context: Context): String? =
        prefs(context).getString("relay_saved_host_ip", null)?.takeIf { it.isNotBlank() }
    fun setRelaySavedHostIp(context: Context, ip: String?) =
        prefs(context).edit().putString("relay_saved_host_ip", ip).apply()

    fun videoPassthrough(context: Context): Boolean =
        prefs(context).getBoolean("video_passthrough", false)
    fun setVideoPassthrough(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("video_passthrough", value).apply()

    /**
     * Zero-Recode Hardware Dongle Mode (default ON for Spare Phone):
     * Bypasses VirtualDisplay, AaVideoDecoder, and CarVideoEncoder on the Spare Phone,
     * forwarding raw H.264 NAL units from Main Phone straight to car USB in <1ms.
     */
    fun dongleZeroRecode(context: Context): Boolean =
        prefs(context).getBoolean("dongle_zero_recode", true)
    fun setDongleZeroRecode(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("dongle_zero_recode", value).apply()

    fun effectiveVideoPassthrough(context: Context): Boolean =
        videoPassthrough(context) ||
            (deviceRole(context) == DeviceRole.CAR_DONGLE && dongleZeroRecode(context))

    fun shizukuStopDelaySec(context: Context): Int =
        prefs(context).getString("shizuku_stop_delay_sec", "180")?.toIntOrNull() ?: 180
    fun setShizukuStopDelaySec(context: Context, sec: Int) =
        prefs(context).edit().putString("shizuku_stop_delay_sec", sec.toString()).apply()

    /**
     * Unified Main Phone hybrid standby: allows a phone in NORMAL (wired) mode to ALSO
     * accept Spare Phone BLE Auto-Pilot connections automatically whenever no USB cable is plugged in.
     */
    fun unifiedWirelessStandby(context: Context): Boolean =
        prefs(context).getBoolean("unified_wireless_standby", false)
    fun setUnifiedWirelessStandby(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("unified_wireless_standby", value).apply()

    /** True if this device should listen for Spare Phone BLE Auto-Pilot beacons when not on USB cable. */
    fun isMainPhoneWirelessReady(context: Context): Boolean {
        val role = deviceRole(context)
        return autoPilotEnabled(context) && autoPilotBleEnabled(context) && (
            (role == DeviceRole.POCKET_PHONE && pocketAlwaysReady(context)) ||
                (role == DeviceRole.NORMAL && unifiedWirelessStandby(context))
            )
    }

    /**
     * One-time v3.4 marathon stability migration: moves legacy aggressive 5s Shizuku stop delay to
     * 3 minutes (keeps AA warm across quick stops/resets) and switches legacy H.264 High Profile
     * off for rock-solid CBR stability on embedded head units (users can still re-enable anytime).
     */
    fun applyV34StabilityDefaultsOnce(context: Context) {
        val p = prefs(context)
        if (p.getBoolean("migrated_v34_stability", false)) return
        val editor = p.edit().putBoolean("migrated_v34_stability", true)
        if (p.getString("shizuku_stop_delay_sec", null) == "5") {
            editor.putString("shizuku_stop_delay_sec", "180")
        }
        if (p.getBoolean("h264_high_profile", false)) {
            editor.putBoolean("h264_high_profile", false)
        }
        editor.apply()
    }

    fun autoSearchWireless(context: Context): Boolean =
        prefs(context).getBoolean("auto_search_wireless", false)
    fun setAutoSearchWireless(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("auto_search_wireless", value).apply()

    fun btPrewarmAa(context: Context): Boolean =
        prefs(context).getBoolean("bt_prewarm_aa", false)
    fun setBtPrewarmAa(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("bt_prewarm_aa", value).apply()

    fun autoPilotEnabled(context: Context): Boolean =
        prefs(context).getBoolean("autopilot_enabled", true)
    fun setAutoPilotEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("autopilot_enabled", value).apply()

    fun donglePairedMainName(context: Context): String? =
        prefs(context).getString("dongle_paired_main_name", null)?.takeIf { it.isNotBlank() }
    fun donglePairedMainAddress(context: Context): String? =
        prefs(context).getString("dongle_paired_main_address", null)?.takeIf { it.isNotBlank() }
    fun setDonglePairedMainDevice(context: Context, name: String?, address: String?) {
        prefs(context).edit()
            .putString("dongle_paired_main_name", name)
            .putString("dongle_paired_main_address", address)
            .apply()
    }

    fun dongleKioskDim(context: Context): Boolean =
        prefs(context).getBoolean("dongle_kiosk_dim", true)
    fun setDongleKioskDim(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("dongle_kiosk_dim", value).apply()

    fun autoPilotBleEnabled(context: Context): Boolean =
        prefs(context).getBoolean("autopilot_ble_enabled", true)
    fun setAutoPilotBleEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("autopilot_ble_enabled", value).apply()

    fun dongleAutoWakeOnPower(context: Context): Boolean =
        prefs(context).getBoolean("dongle_auto_wake_on_power", true)
    fun setDongleAutoWakeOnPower(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("dongle_auto_wake_on_power", value).apply()

    fun pocketAlwaysReady(context: Context): Boolean =
        prefs(context).getBoolean("pocket_always_ready", true)
    fun setPocketAlwaysReady(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("pocket_always_ready", value).apply()

    fun autoPilotWifiBand(context: Context): WifiBandPref =
        when (prefs(context).getString("autopilot_wifi_band", "auto_5ghz")) {
            "5ghz" -> WifiBandPref.BAND_5GHZ
            "2ghz" -> WifiBandPref.BAND_2GHZ
            else -> WifiBandPref.AUTO_5GHZ
        }
    fun setAutoPilotWifiBand(context: Context, pref: WifiBandPref) {
        val v = when (pref) {
            WifiBandPref.AUTO_5GHZ -> "auto_5ghz"
            WifiBandPref.BAND_5GHZ -> "5ghz"
            WifiBandPref.BAND_2GHZ -> "2ghz"
        }
        prefs(context).edit().putString("autopilot_wifi_band", v).apply()
    }

    fun resetAdvancedToDefaults(context: Context) {
        prefs(context).edit()
            .putBoolean("video_passthrough", false)
            .putString("video_frame_rate", "0")
            .putString("video_bitrate_kbps", "0")
            .putBoolean("adaptive_bitrate", true)
            .putBoolean("h264_high_profile", false)
            .putBoolean("video_downscale_720p", false)
            .putString("video_resolution_mode", "auto")
            .putBoolean("video_dpi_auto", true)
            .putString("aa_fill_mode", "fit")
            .putBoolean("aa_auto_crop", true)
            .putString("car_orientation", "auto")
            .putBoolean("auto_apply_car_profile", true)
            .putString("wireless_mode", "carbitlink_p2p")
            .putBoolean("debug_verbose_logging", false)
            .putBoolean("debug_overlay", false)
            .apply()
    }
}
