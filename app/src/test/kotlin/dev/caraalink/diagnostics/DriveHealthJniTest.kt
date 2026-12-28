package dev.caraalink.diagnostics

import dev.caraalink.audio.ShizukuAudioRouter
import dev.caraalink.nativebridge.NativeBridge
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveHealthJniTest {

    @Test
    fun marathonDriveEvaluatesToAPlusAndFormatsShareText() {
        val input = JSONObject().apply {
            put("carName", "Geely Emgrand")
            put("linkType", "USB Cable (QDLink)")
            put("projectionMode", "Android Auto")
            put("audioMode", "Shizuku 48kHz PCM Router")
            put("startedAtMs", 1_700_000_000_000L)
            put("endedAtMs", 1_700_003_600_000L)
            put("framesEncoded", 108_000L)
            put("framesSent", 108_000L)
            put("framesDropped", 0L)
            put("keyframesRequested", 1L)
            put("aaReconnects", 0L)
            put("usbReconnects", 0L)
            put("audioUnderruns", 0L)
            put("bitrateSamplesKbps", JSONArray(listOf(3800.0, 3810.0, 3795.0, 3802.0)))
            put("fpsSamples", JSONArray(listOf(30.0, 30.0, 29.9)))
            put("startTempC", 30.5)
            put("peakTempC", 35.1)
            put("peakThermalStatus", 0)
        }.toString()

        val reportJson = NativeBridge.evaluateDriveHealthJson(input)
        assertNotNull(reportJson)
        val report = DriveHealthStore.parseReport(reportJson!!)
        assertNotNull(report)
        assertEquals("A+", report!!.grade)
        assertEquals(100, report.score)
        assertEquals(3600L, report.durationSec)
        assertEquals("Cool", report.thermalHeadroom)
        assertEquals("1h 00m", DriveHealthStore.formatDuration(report.durationSec))

        val share = DriveHealthStore.formatShareText(report)
        assertTrue(share.contains("Grade A+ (100/100)"))
        assertTrue(share.contains("Geely Emgrand"))
    }

    @Test
    fun audioRmsComputationHandlesSilenceAndSignal() {
        val silence = ByteArray(100)
        assertEquals(0f, ShizukuAudioRouter.computeRms16(silence, silence.size), 0.0001f)

        // Full-scale +16384 (~0.5 amplitude) 16-bit LE samples
        val halfScale = ByteArray(20)
        for (i in 0 until 10) {
            halfScale[i * 2] = 0x00
            halfScale[i * 2 + 1] = 0x40 // 0x4000 = 16384 = 0.5
        }
        assertEquals(0.5f, ShizukuAudioRouter.computeRms16(halfScale, halfScale.size), 0.01f)
    }
}
