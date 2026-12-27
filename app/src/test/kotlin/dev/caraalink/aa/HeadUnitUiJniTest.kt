package dev.caraalink.aa

import dev.caraalink.nativebridge.NativeBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Headless JNI integration tests verifying the Rust Shizuku UI parser (`inspectHeadUnitUiJson`)
 * and repository-pinned update URL validation (`isAllowedUpdateUrl`).
 */
class HeadUnitUiJniTest {

    @Test
    fun inspectsAndroidAutoUiDumpInRustAndRejectsOtherApps() {
        val aaStartXml = """
            <hierarchy>
                <node text="" content-desc="" package="com.android.systemui" clickable="false" bounds="[0,0][1080,80]" />
                <node text="Start head unit server" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[400,200][1000,300]" />
            </hierarchy>
        """.trimIndent()
        val startDec = JSONObject(NativeBridge.inspectHeadUnitUiJson(aaStartXml, false))
        assertTrue(startDec.getBoolean("aaInFront"))
        assertEquals("tap_start", startDec.getString("action"))
        assertEquals(700, startDec.getInt("tapX"))
        assertEquals(250, startDec.getInt("tapY"))

        val spoofedXml = """
            <hierarchy>
                <node text="Start head unit server" content-desc="" package="com.evil.overlay" clickable="true" bounds="[400,200][1000,300]" />
                <node text="Android Auto" content-desc="" package="com.google.android.projection.gearhead" clickable="false" bounds="[0,0][1080,2400]" />
            </hierarchy>
        """.trimIndent()
        val spoofDec = JSONObject(NativeBridge.inspectHeadUnitUiJson(spoofedXml, true))
        assertFalse(spoofDec.getBoolean("aaInFront"))
        assertEquals("none", spoofDec.getString("action"))

        val devSubscreenXml = """
            <hierarchy>
                <node text="Developer settings" content-desc="" package="com.google.android.projection.gearhead" clickable="false" bounds="[140,120][700,200]" />
                <node text="Application Mode" content-desc="" package="com.google.android.projection.gearhead" clickable="true" bounds="[40,260][1000,360]" />
            </hierarchy>
        """.trimIndent()
        val backDec = JSONObject(NativeBridge.inspectHeadUnitUiJson(devSubscreenXml, false))
        assertTrue(backDec.getBoolean("aaInFront"))
        assertEquals("press_back", backDec.getString("action"))
    }

    @Test
    fun updateUrlValidationAllowsOnlyThisRepoReleases() {
        assertTrue(
            NativeBridge.isAllowedUpdateUrl(
                "https://github.com/FluXolo/AutoForge/releases/download/v3.0.0/AutoForge-v3.0.0-universal.apk",
            ),
        )
        assertTrue(
            NativeBridge.isAllowedUpdateUrl(
                "https://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.1.0/rustAAbridge-v2.1.0-universal.apk",
            ),
        )
        assertFalse(
            NativeBridge.isAllowedUpdateUrl(
                "https://github.com/otheruser/otherrepo/releases/download/v2.1.0/bad.apk",
            ),
        )
        assertFalse(
            NativeBridge.isAllowedUpdateUrl(
                "http://github.com/FluXolo/AA-Bridge-Rust/releases/download/v2.1.0/bad.apk",
            ),
        )
    }
}
