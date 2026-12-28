package dev.caraalink.betterauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit & round-trip math tests for [SlippyTileMath] powering BetterAuto Cockpit's
 * zero-SDK Live GPS Road Map.
 */
class SlippyTileMathTest {

    @Test
    fun roundTripWebMercatorAcrossWorldCitiesAndZooms() {
        val points = listOf(
            30.0444 to 31.2357, // Cairo, Egypt
            31.2001 to 29.9187, // Alexandria, Egypt
            51.5074 to -0.1278, // London
            40.7128 to -74.0060, // New York
            35.6762 to 139.6503, // Tokyo
            -33.8688 to 151.2093, // Sydney
            0.0 to 0.0, // Null Island
            24.7136 to 46.6753, // Riyadh
        )
        for (zoom in SlippyTileMath.MIN_ZOOM..SlippyTileMath.MAX_ZOOM) {
            for ((lat, lon) in points) {
                val (tx, ty) = SlippyTileMath.latLonToTileFractional(lat, lon, zoom)
                val (lat2, lon2) = SlippyTileMath.tileFractionalToLatLon(tx, ty, zoom)
                assertEquals("lat mismatch at z=$zoom for ($lat,$lon)", lat, lat2, 1e-4)
                assertEquals("lon mismatch at z=$zoom for ($lat,$lon)", lon, lon2, 1e-4)
            }
        }
    }

    @Test
    fun wrapTileXAndValidTileYHandleBoundaries() {
        assertEquals(0, SlippyTileMath.wrapTileX(0, 16))
        assertEquals(65535, SlippyTileMath.wrapTileX(-1, 16))
        assertEquals(0, SlippyTileMath.wrapTileX(65536, 16))
        assertTrue(SlippyTileMath.isValidTileY(0, 16))
        assertTrue(SlippyTileMath.isValidTileY(65535, 16))
        assertFalse(SlippyTileMath.isValidTileY(-1, 16))
        assertFalse(SlippyTileMath.isValidTileY(65536, 16))
    }

    @Test
    fun tileUrlsAreStrictHttpsWithDarkLightStylesAndOsmFallback() {
        val dark = SlippyTileMath.tileUrls(SlippyTileMath.MapStyle.DARK, 16, 38450, 27012)
        assertEquals(2, dark.size)
        assertTrue(dark.all { it.startsWith("https://") })
        assertTrue(dark[0].contains("basemaps.cartocdn.com/dark_all/16/38450/27012@2x.png"))
        assertEquals("https://tile.openstreetmap.org/16/38450/27012.png", dark[1])

        val light = SlippyTileMath.tileUrls(SlippyTileMath.MapStyle.LIGHT, 16, 38450, 27012)
        assertTrue(light[0].contains("basemaps.cartocdn.com/rastertiles/voyager/16/38450/27012@2x.png"))
    }

    @Test
    fun metersPerTileHalvesEveryZoomLevel() {
        val m15 = SlippyTileMath.metersPerTile(30.0444, 15)
        val m16 = SlippyTileMath.metersPerTile(30.0444, 16)
        assertEquals(m15 / 2.0, m16, 0.01)
        assertTrue(SlippyTileMath.metersPerTile(0.0, 15) > SlippyTileMath.metersPerTile(60.0, 15))
    }
}
