package dev.caraalink.betterauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for BetterAuto Turn-by-Turn Navigation math, Polyline5/Polyline6
 * decoding, Photon place search parsing, Valhalla & OSRM response parsing, and place storage.
 */
class BetterAutoNavigationTest {

    @Test
    fun haversineComputesAccurateDistanceBetweenCairoLandmarks() {
        // Tahrir Square (30.0444, 31.2357) to Giza Pyramids (29.9792, 31.1342) ~ 12.2 km
        val dist = BetterAutoNavMath.haversineMeters(30.0444, 31.2357, 29.9792, 31.1342)
        assertTrue("expected ~12.2 km, got $dist m", dist in 11_800.0..12_600.0)
    }

    @Test
    fun decodePolyline5DecodesClassicGoogleEncodedExample() {
        val pts = BetterAutoNavMath.decodePolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@", precision = 5)
        assertEquals(3, pts.size)
        assertEquals(38.5, pts[0].first, 1e-4)
        assertEquals(-120.2, pts[0].second, 1e-4)
        assertEquals(40.7, pts[1].first, 1e-4)
        assertEquals(-120.95, pts[1].second, 1e-4)
        assertEquals(43.252, pts[2].first, 1e-4)
        assertEquals(-126.453, pts[2].second, 1e-4)
    }

    @Test
    fun parsePhotonResponseExtractsNameAddressAndCoordinates() {
        val sample = """
            {
              "features": [
                {
                  "geometry": { "coordinates": [31.2357, 30.0444] },
                  "properties": { "name": "Tahrir Square", "city": "Cairo", "country": "Egypt" }
                }
              ]
            }
        """.trimIndent()
        val parsed = BetterAutoNavMath.parsePhotonResponse(sample)
        assertEquals(1, parsed.size)
        assertEquals("Tahrir Square", parsed[0].name)
        assertEquals("Cairo, Egypt", parsed[0].address)
        assertEquals(30.0444, parsed[0].lat, 1e-5)
        assertEquals(31.2357, parsed[0].lon, 1e-5)
    }

    @Test
    fun parseOsrmRouteParsesGeometryDistanceAndManeuvers() {
        val sample = """
            {
              "routes": [
                {
                  "distance": 4200.0,
                  "duration": 360.0,
                  "geometry": "_p~iF~ps|U_ulLnnqC_mqNvxq`@",
                  "legs": [
                    {
                      "steps": [
                        {
                          "name": "Corniche El Nil",
                          "distance": 1200.0,
                          "duration": 100.0,
                          "maneuver": { "type": "turn", "modifier": "right", "location": [-120.2, 38.5] }
                        },
                        {
                          "name": "",
                          "distance": 0.0,
                          "duration": 0.0,
                          "maneuver": { "type": "arrive", "modifier": "", "location": [-126.453, 43.252] }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val dest = NavDestination("Dest", null, 43.252, -126.453)
        val route = BetterAutoNavMath.parseOsrmRoute(sample, dest)
        assertNotNull(route)
        assertEquals(3, route!!.points.size)
        assertEquals(2, route.maneuvers.size)
        assertEquals(ManeuverKind.RIGHT, route.maneuvers[0].kind)
        assertTrue(route.maneuvers[0].instruction.contains("Corniche El Nil"))
        assertEquals(ManeuverKind.ARRIVE, route.maneuvers[1].kind)
    }

    @Test
    fun savedPlacesRoundTripSerializationPreservesFields() {
        val places = listOf(
            NavDestination("Home", "New Cairo", 30.0131, 31.4913),
            NavDestination("Work", null, 30.0566, 31.2262),
        )
        val encoded = BetterAutoNavigator.serializePlaces(places)
        val decoded = BetterAutoNavigator.deserializePlaces(encoded)
        assertEquals(places.size, decoded.size)
        assertEquals("Home", decoded[0].name)
        assertEquals("New Cairo", decoded[0].address)
        assertEquals(30.0131, decoded[0].lat, 1e-6)
        assertEquals(null, decoded[1].address)
    }

    @Test
    fun distanceAndDurationFormatCleanlyInMetricAndImperial() {
        assertEquals("250 m", BetterAutoNavMath.formatDistance(240.0, useMph = false))
        assertEquals("2.5 km", BetterAutoNavMath.formatDistance(2500.0, useMph = false))
        assertEquals("1h 15m", BetterAutoNavMath.formatDuration(4500.0))
        assertEquals("8 min", BetterAutoNavMath.formatDuration(480.0))
    }
}
