package dev.caraalink.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure-JVM unit tests for Power Saving Mode adaptive encoder protection. */
class PowerSaveGuardTest {

    @Test
    fun normalModePreservesFullRequestedFpsAndBitrate() {
        val (fps, br) = PowerSaveGuard.safeEncoderParams(60, 3_801_600, powerSaveActive = false)
        assertEquals(60, fps)
        assertEquals(3_801_600, br)
    }

    @Test
    fun powerSavingModeCapsHighFpsAndBitrateToPreventCpuStall() {
        val (fps, br) = PowerSaveGuard.safeEncoderParams(60, 3_801_600, powerSaveActive = true)
        assertEquals(30, fps)
        assertEquals(2_500_000, br)
    }

    @Test
    fun powerSavingModeClampsLowerBoundsSafely() {
        val (fps, br) = PowerSaveGuard.safeEncoderParams(24, 1_800_000, powerSaveActive = true)
        assertEquals(24, fps)
        assertEquals(1_800_000, br)
    }
}
