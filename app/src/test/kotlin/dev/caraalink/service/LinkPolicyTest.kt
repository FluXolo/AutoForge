package dev.caraalink.service

import dev.caraalink.connection.CarLink
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPolicyTest {
    private val error = ConnectionSnapshot(phase = ConnectionPhase.ERROR)

    @Test
    fun stopsOnlyOnTheChangeIntoError() {
        assertTrue(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.STREAMING, error))
        // A leftover ERROR must not stop a new cable session's first update.
        assertFalse(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.ERROR, error.copy(link = CarLink.CABLE)))
        assertFalse(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.STREAMING, error.copy(link = CarLink.WIRELESS)))
        assertFalse(UsbLinkForegroundService.shouldStopOnError(ConnectionPhase.ATTACHED, ConnectionSnapshot(phase = ConnectionPhase.STREAMING)))
    }

    @Test
    fun failedAttemptsKeepTryingInsideTheReconnectWindow() {
        assertEquals(null, UsbLinkForegroundService.afterFailedAttempt(reconnectUntil = 120_000, now = 60_000))
        assertEquals(dev.caraalink.connection.WirelessPhase.FAILED, UsbLinkForegroundService.afterFailedAttempt(reconnectUntil = 120_000, now = 120_001))
        assertEquals(dev.caraalink.connection.WirelessPhase.FAILED, UsbLinkForegroundService.afterFailedAttempt(reconnectUntil = 0, now = 5_000))
    }

    @Test
    fun qdAbsentAccessoryStopsAfterGraceChecks() {
        assertFalse(dev.caraalink.nativebridge.NativeBridge.qdAbsentAccessoryShouldStop(0))
        assertFalse(dev.caraalink.nativebridge.NativeBridge.qdAbsentAccessoryShouldStop(1))
        assertFalse(dev.caraalink.nativebridge.NativeBridge.qdAbsentAccessoryShouldStop(4))
        assertTrue(dev.caraalink.nativebridge.NativeBridge.qdAbsentAccessoryShouldStop(5))
        assertTrue(dev.caraalink.nativebridge.NativeBridge.qdAbsentAccessoryShouldStop(50))
        assertEquals(1_500L, dev.caraalink.nativebridge.NativeBridge.qdReconnectDelayMs(1))
        assertEquals(15_000L, dev.caraalink.nativebridge.NativeBridge.qdReconnectDelayMs(10))
    }
}
