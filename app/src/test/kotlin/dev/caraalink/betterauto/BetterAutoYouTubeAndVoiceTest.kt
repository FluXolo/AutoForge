package dev.caraalink.betterauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests covering BetterAuto YouTube URL extraction & security allowlist,
 * Voice Command parsing, Open-Meteo weather JSON decoding, and OBD-II DTC lookup.
 */
class BetterAutoYouTubeAndVoiceTest {

    @Test
    fun youtubeExtractWatchUrlHandlesAllLinkFormats() {
        assertEquals(
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            BetterAutoYouTubeUrls.extractWatchUrl("https://youtu.be/dQw4w9WgXcQ?si=abc"),
        )
        assertEquals(
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            BetterAutoYouTubeUrls.extractWatchUrl("Check this out: https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s"),
        )
        assertEquals(
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            BetterAutoYouTubeUrls.extractWatchUrl("https://youtube.com/shorts/dQw4w9WgXcQ"),
        )
        assertEquals(
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            BetterAutoYouTubeUrls.extractWatchUrl("dQw4w9WgXcQ"),
        )
        assertNull(BetterAutoYouTubeUrls.extractWatchUrl("https://evil.example.com/phish"))
    }

    @Test
    fun youtubeNavigationAllowlistBlocksInsecureAndThirdPartyDomains() {
        assertTrue(BetterAutoYouTubeUrls.isAllowedNavigationUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(BetterAutoYouTubeUrls.isAllowedNavigationUrl("https://music.youtube.com/"))
        assertTrue(BetterAutoYouTubeUrls.isAllowedNavigationUrl("https://accounts.google.com/ServiceLogin"))
        assertFalse(BetterAutoYouTubeUrls.isAllowedNavigationUrl("http://m.youtube.com/"))
        assertFalse(BetterAutoYouTubeUrls.isAllowedNavigationUrl("javascript:alert(1)"))
        assertFalse(BetterAutoYouTubeUrls.isAllowedNavigationUrl("intent://youtube.com/#Intent;end"))
        assertFalse(BetterAutoYouTubeUrls.isAllowedNavigationUrl("https://phishing-youtube.evil.com/"))
    }

    @Test
    fun voiceCommandParserRecognizesNavYouTubeCallsMediaAndTabs() {
        assertEquals(
            BetterAutoVoiceCommand.Navigate("Cairo Airport"),
            BetterAutoCommandParser.parse("Navigate to Cairo Airport"),
        )
        assertEquals(
            BetterAutoVoiceCommand.StopNavigation,
            BetterAutoCommandParser.parse("stop navigation"),
        )
        assertEquals(
            BetterAutoVoiceCommand.PlayYouTube("lofi beats"),
            BetterAutoCommandParser.parse("play lofi beats on youtube"),
        )
        assertEquals(
            BetterAutoVoiceCommand.PlayYouTube("top gear"),
            BetterAutoCommandParser.parse("YouTube top gear"),
        )
        assertEquals(
            BetterAutoVoiceCommand.Call("Ahmed"),
            BetterAutoCommandParser.parse("call Ahmed"),
        )
        assertEquals(
            BetterAutoVoiceCommand.Media(BetterAutoVoiceCommand.MediaAction.NEXT),
            BetterAutoCommandParser.parse("next song"),
        )
        assertEquals(
            BetterAutoVoiceCommand.OpenTab(BetterAutoTab.YOUTUBE),
            BetterAutoCommandParser.parse("open youtube"),
        )
        assertEquals(
            BetterAutoVoiceCommand.ReadMessages,
            BetterAutoCommandParser.parse("read my messages"),
        )
        assertEquals(
            BetterAutoVoiceCommand.QuietMode(true),
            BetterAutoCommandParser.parse("quiet mode on"),
        )
    }

    @Test
    fun openMeteoWeatherParserExtractsTempAndCondition() {
        val sample = """{"current":{"temperature_2m":23.4,"weather_code":1,"is_day":1}}"""
        val w = BetterAutoWeatherCalendar.parseOpenMeteo(sample)
        assertNotNull(w)
        assertTrue(w!!.available)
        assertEquals("23°C", w.formattedTemp(useImperial = false))
        assertEquals("74°F", w.formattedTemp(useImperial = true))
        assertEquals("Partly cloudy", w.conditionText)
    }

    @Test
    fun dtcLibraryExplainsKnownAndGenericCodesInPlainEnglish() {
        assertTrue(BetterAutoDtcLibrary.describe("P0420").contains("Catalyst"))
        assertTrue(BetterAutoDtcLibrary.describe("p0301").contains("Cylinder 1 misfire"))
        assertTrue(BetterAutoDtcLibrary.describe("U0999").contains("CAN bus"))
    }
}
