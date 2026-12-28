package dev.caraalink.obd

import dev.caraalink.nativebridge.NativeBridge
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdNativeBridgeTest {

    @Test
    fun mode01PidsAndCanHeadersParseThroughJni() {
        val rpmJson = NativeBridge.obdParseMode01Json("010C", "SEARCHING...\r\n41 0C 1A F8\r\n>")
        assertNotNull(rpmJson)
        assertEquals(1726.0, JSONObject(rpmJson!!).getDouble("value"), 0.01)

        // 11-bit CAN header (odd hex length: 7E8 + 03 41 0D 50)
        val spdJson = NativeBridge.obdParseMode01Json("010D", "7E803410D50\r>")
        assertNotNull(spdJson)
        assertEquals(80.0, JSONObject(spdJson!!).getDouble("value"), 0.01)

        val ectJson = NativeBridge.obdParseMode01Json("0105", "410582\r>")
        assertEquals(90.0, JSONObject(ectJson!!).getDouble("value"), 0.01)

        val stftJson = NativeBridge.obdParseMode01Json("0106", "41 06 88")
        assertEquals(6.25, JSONObject(stftJson!!).getDouble("value"), 0.01)

        assertNull(NativeBridge.obdParseMode01Json("010C", "NO DATA\r>"))
        assertEquals(14.2, NativeBridge.obdParseAtrvVolts("14.2V\r>"), 0.01)
        assertTrue(NativeBridge.obdParseAtrvVolts("NO DATA") < 0.0)
        assertEquals(45.0, NativeBridge.obdComputeBoostKpa(145.0, 100.0), 0.01)
    }

    @Test
    fun dtcDecoderAndClearAckAndHudTextWork() {
        val arr = JSONArray(
            NativeBridge.obdParseDtcsJson(
                "00A\r\n0: 47 04 03 00 40 35\r\n1: 92 00 C1 00 00 00\r\n>",
                true,
            ),
        )
        assertEquals(4, arr.length())
        assertEquals("P0300", arr.getJSONObject(0).getString("code"))
        assertEquals("C0035", arr.getJSONObject(1).getString("code"))
        assertEquals("B1200", arr.getJSONObject(2).getString("code"))
        assertEquals("U0100", arr.getJSONObject(3).getString("code"))

        assertTrue(NativeBridge.obdIsClearAck("44\r\n>"))
        assertFalse(NativeBridge.obdIsClearAck("NO DATA\r>"))

        val snap = ObdManager.ObdSnapshot(
            state = ObdManager.State.CONNECTED,
            rpm = 2450,
            coolantC = 89,
            boostPsi = 4.2,
            batteryVolts = 14.1,
        )
        assertEquals("2450 RPM · 89°C · +4.2 psi · 14.1V", snap.compactHudText())
    }
}
