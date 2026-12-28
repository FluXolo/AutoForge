package dev.caraalink.betterauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for Built-in BetterAuto Cockpit trip math and compass direction formatting. */
class BetterAutoStateTest {

    @Test
    fun cardinalDirectionMapsAllEightCompassSectors() {
        assertEquals("N", TripGpsState(bearingDeg = 0f).cardinalDirection())
        assertEquals("N", TripGpsState(bearingDeg = 355f).cardinalDirection())
        assertEquals("NE", TripGpsState(bearingDeg = 45f).cardinalDirection())
        assertEquals("E", TripGpsState(bearingDeg = 90f).cardinalDirection())
        assertEquals("SE", TripGpsState(bearingDeg = 135f).cardinalDirection())
        assertEquals("S", TripGpsState(bearingDeg = 180f).cardinalDirection())
        assertEquals("SW", TripGpsState(bearingDeg = 225f).cardinalDirection())
        assertEquals("W", TripGpsState(bearingDeg = 270f).cardinalDirection())
        assertEquals("NW", TripGpsState(bearingDeg = 315f).cardinalDirection())
        assertEquals("W", TripGpsState(bearingDeg = -90f).cardinalDirection())
    }

    @Test
    fun averageSpeedComputesReasonableKmhAfterElapsedTrip() {
        val tenMinAgo = System.currentTimeMillis() - 600_000L
        val trip = TripGpsState(
            hasFix = true,
            distanceMeters = 10_000.0, // 10 km in 10 min = 60 km/h
            startedAtMs = tenMinAgo,
        )
        assertTrue("expected ~60 km/h, got ${trip.avgSpeedKmh}", trip.avgSpeedKmh in 58f..62f)
    }
}
