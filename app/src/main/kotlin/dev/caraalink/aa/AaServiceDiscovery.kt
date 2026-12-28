package dev.caraalink.aa

import android.content.Context
import dev.caraalink.link.CarScreenInfo
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import org.json.JSONObject

/**
 * Thin Kotlin wrapper for Android Auto `SERVICE_DISCOVERY_RESPONSE` configuration.
 * Resolution selection, auto-crop margin calculation, and protobuf encoding all
 * live in Rust (`aa-proto::service_discovery`).
 */
object AaServiceDiscovery {

    enum class AaResolution(val protocolValue: Int, val width: Int, val height: Int) {
        R800X480(1, 800, 480),
        R1280X720(2, 1280, 720),
        R1920X1080(3, 1920, 1080),
        R2560X1440(4, 2560, 1440),
        R3840X2160(5, 3840, 2160),
        R720X1280(6, 720, 1280),
        R1080X1920(7, 1080, 1920),
        R1440X2560(8, 1440, 2560),
        R2160X3840(9, 2160, 3840);

        companion object {
            fun fromProtocolValue(value: Int): AaResolution =
                entries.firstOrNull { it.protocolValue == value } ?: R1920X1080
        }
    }

    const val FPS_60 = 1
    const val FPS_30 = 2
    const val DRIVER_POSITION_LEFT = 0

    data class Config(
        val resolution: AaResolution = AaResolution.R1920X1080,
        val frameRate: Int = FPS_30,
        val density: Int = 160,
        val touchWidth: Int = 1920,
        val touchHeight: Int = 720,
        val widthMargin: Int = 0,
        val heightMargin: Int = 0,
        val displayName: String = "AutoForge",
        val driverPosition: Int = DRIVER_POSITION_LEFT,
        val phoneMediaAudio: Boolean = false,
        val preferPcmAudio: Boolean = false,
    )

    fun resolveConfigJson(context: Context, preview: Boolean = false): String {
        val isCustom = AppSettings.resolutionMode(context) == AppSettings.ResolutionMode.CUSTOM
        val customWh = if (isCustom) AppSettings.customResolution(context) else null
        val metrics = context.resources.displayMetrics
        val carOrientationPortrait: Any = when (AppSettings.carOrientation(context)) {
            AppSettings.CarOrientation.PORTRAIT -> true
            AppSettings.CarOrientation.LANDSCAPE -> false
            AppSettings.CarOrientation.AUTO -> JSONObject.NULL
        }
        val prefFps = AppSettings.frameRate(context)
        val effectiveFps = if (prefFps > 0) prefFps else CarScreenInfo.fps.takeIf { it > 0 } ?: 30
        // In Spare Phone (Car Dongle) mode, prefer native 720p (1280x720) whenever the dongle is
        // 2.4 GHz-only or running Zero-Recode Passthrough: cuts Wi-Fi bitrate by 2.25x (~2.5-3.8 Mbps
        // vs 6-12 Mbps for 1080p) and matches 720p car head units 1:1 with zero vertical scaling.
        val isDongle = AppSettings.deviceRole(context) == AppSettings.DeviceRole.CAR_DONGLE
        val smart720p = AppSettings.videoDownscale720p(context) ||
            (isDongle && (!dev.caraalink.relay.RelayManager.is5GHzSupported(context) || AppSettings.effectiveVideoPassthrough(context)))
        val input = JSONObject().apply {
            put("preview", preview)
            put("customWidth", customWh?.first ?: JSONObject.NULL)
            put("customHeight", customWh?.second ?: JSONObject.NULL)
            put("carOrientationPortrait", carOrientationPortrait)
            put("carScreenIsPortrait", CarScreenInfo.isPortrait ?: JSONObject.NULL)
            put("carWidth", CarScreenInfo.width)
            put("carHeight", CarScreenInfo.height)
            put("downscale720p", smart720p)
            put("frameRateHz", effectiveFps)
            put("dpiAuto", AppSettings.videoDpiAuto(context))
            put("dpiManual", AppSettings.manualVideoDpi(context))
            put("autoCrop", AppSettings.aaAutoCrop(context))
            put("fillModeIsFit", AppSettings.aaFillMode(context) == AppSettings.AaFillMode.FIT)
            put("phoneMediaAudio", AppSettings.aaAudioRoute(context) == AppSettings.AaAudioRoute.PHONE_DIRECT)
            put(
                "preferPcmAudio",
                AppSettings.aaAudioRoute(context) == AppSettings.AaAudioRoute.LOSSLESS_PCM ||
                    (
                        AppSettings.projectionMode(context) == AppSettings.ProjectionMode.BETTERAUTO_APP &&
                            AppSettings.aaAudioRoute(context) != AppSettings.AaAudioRoute.PHONE_DIRECT
                        ),
            )
            put("displayWidthPx", metrics.widthPixels)
            put("displayHeightPx", metrics.heightPixels)
            put("displayDensityDpi", metrics.densityDpi)
        }
        return NativeBridge.resolveAaDiscoveryConfigJson(input.toString())
    }

    fun configFromSettings(context: Context, preview: Boolean = false): Config {
        val obj = JSONObject(resolveConfigJson(context, preview))
        return Config(
            resolution = AaResolution.fromProtocolValue(obj.optInt("resolutionProtocolValue", 3)),
            frameRate = obj.optInt("frameRate", FPS_30),
            density = obj.optInt("density", 160),
            touchWidth = obj.optInt("touchWidth", 1920),
            touchHeight = obj.optInt("touchHeight", 720),
            widthMargin = obj.optInt("widthMargin", 0),
            heightMargin = obj.optInt("heightMargin", 0),
            displayName = obj.optString("displayName", "AutoForge"),
            driverPosition = obj.optInt("driverPosition", DRIVER_POSITION_LEFT),
            phoneMediaAudio = obj.optBoolean("phoneMediaAudio", false),
            preferPcmAudio = obj.optBoolean("preferPcmAudio", false),
        )
    }

    fun toDtoJson(config: Config): String = JSONObject().apply {
        put("resolutionProtocolValue", config.resolution.protocolValue)
        put("videoWidth", config.resolution.width)
        put("videoHeight", config.resolution.height)
        put("frameRate", config.frameRate)
        put("density", config.density)
        put("touchWidth", config.touchWidth)
        put("touchHeight", config.touchHeight)
        put("widthMargin", config.widthMargin)
        put("heightMargin", config.heightMargin)
        put("displayName", config.displayName)
        put("driverPosition", config.driverPosition)
        put("phoneMediaAudio", config.phoneMediaAudio)
        put("preferPcmAudio", config.preferPcmAudio)
    }.toString()

    fun describe(config: Config = Config()): String =
        NativeBridge.describeAaDiscoveryConfigJson(toDtoJson(config))
}
