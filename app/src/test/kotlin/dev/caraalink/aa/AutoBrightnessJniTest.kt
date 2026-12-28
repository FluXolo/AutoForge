package dev.caraalink.aa

import dev.caraalink.nativebridge.NativeBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBrightnessJniTest {

    @Test
    fun autoBrightnessHysteresisAndHeadlightsWorkThroughJni() {
        // 2026-11-07 12:00 Cairo (+02:00) -> 10:00 UTC
        val cairoNoonMs = 20_764L * 86_400_000L + 10L * 3_600_000L
        val sunAlt = NativeBridge.solarAltitudeDeg(30.04, 31.24, cairoNoonMs)
        assertTrue("Expected Cairo noon sun > 30 deg, got $sunAlt", sunAlt > 30.0)

        // Entering dark tunnel (6 lux <= 25 lux threshold)
        val tunnel = JSONObject(
            NativeBridge.evaluateAutoBrightnessJson(
                hasLatLon = true, lat = 30.04, lon = 31.24, epochMillis = cairoNoonMs,
                localHour = 12, hasLux = true, ambientLux = 6f, luxThreshold = 25f,
                carNightState = -1, previousNight = false, curveEnabled = true,
            ),
        )
        assertTrue(tunnel.getBoolean("isNight"))
        assertTrue(tunnel.getDouble("dimAlpha") > 0.2)

        // Streetlight inside tunnel (40 lux between 25 and 62.5) holds night
        val hold = JSONObject(
            NativeBridge.evaluateAutoBrightnessJson(
                hasLatLon = true, lat = 30.04, lon = 31.24, epochMillis = cairoNoonMs,
                localHour = 12, hasLux = true, ambientLux = 40f, luxThreshold = 25f,
                carNightState = -1, previousNight = true, curveEnabled = true,
            ),
        )
        assertTrue(hold.getBoolean("isNight"))

        // Exiting tunnel (300 lux >= 62.5) restores day & zero dim
        val daylight = JSONObject(
            NativeBridge.evaluateAutoBrightnessJson(
                hasLatLon = true, lat = 30.04, lon = 31.24, epochMillis = cairoNoonMs,
                localHour = 12, hasLux = true, ambientLux = 300f, luxThreshold = 25f,
                carNightState = -1, previousNight = true, curveEnabled = true,
            ),
        )
        assertFalse(daylight.getBoolean("isNight"))
        assertEquals(0.0, daylight.getDouble("dimAlpha"), 0.001)
    }

    @Test
    fun expandedCarProfileSnapshotRoundTripsV36Keys() {
        val raw = JSONObject().apply {
            put("video_bitrate_kbps", "4000")
            put("aa_audio_route", "lossless_pcm")
            put("projection_mode", "betterauto_cockpit")
            put("shizuku_audio_router", true)
            put("night_mode_pref", "auto_solar_ambient")
            put("auto_brightness_curve", true)
            put("ambient_lux_threshold", "25")
            put("ignored_junk", "nope")
        }.toString()
        val snap = NativeBridge.carProfilesSnapshotFromJson(raw)
        assertNotNull(snap)
        val parsed = JSONObject(NativeBridge.carProfilesParseSnapshot(snap!!)!!)
        assertEquals("lossless_pcm", parsed.getString("aa_audio_route"))
        assertEquals("betterauto_cockpit", parsed.getString("projection_mode"))
        assertTrue(parsed.getBoolean("shizuku_audio_router"))
        assertEquals("auto_solar_ambient", parsed.getString("night_mode_pref"))
        assertFalse(parsed.has("ignored_junk"))
    }
}
