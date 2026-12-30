package dev.caraalink.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests verifying Shizuku command allowlists, flag correctness
 * (no invalid `-W` on `start-foreground-service`), silent off-screen `app_process`
 * worker argv construction, and package guardrails.
 */
class HeadUnitAutoStartCmdTest {

    @Test
    fun directStartAndStopCommandsUseUserFlagAndNoInvalidWaitFlag() {
        val fgs = HeadUnitAutoStart.Cmd.startForegroundService(
            0,
            HeadUnitAutoStart.AA_PACKAGE,
            HeadUnitAutoStart.DEFAULT_SERVICE_CLASS,
        ).argv
        assertEquals("/system/bin/am", fgs[0])
        assertEquals("start-foreground-service", fgs[1])
        assertTrue(fgs.contains("--user"))
        assertFalse("start-foreground-service must not pass invalid -W flag", fgs.contains("-W"))
        assertTrue(fgs.contains("-n"))

        val stop = HeadUnitAutoStart.Cmd.stopService(
            0,
            HeadUnitAutoStart.AA_PACKAGE,
            HeadUnitAutoStart.DEFAULT_SERVICE_CLASS,
        ).argv
        assertEquals("/system/bin/am", stop[0])
        assertEquals("stop-service", stop[1])
        assertTrue(stop.contains("--user"))

        val force = HeadUnitAutoStart.Cmd.forceStopPackage(0, HeadUnitAutoStart.AA_PACKAGE).argv
        assertEquals(listOf("/system/bin/am", "force-stop", "--user", "0", HeadUnitAutoStart.AA_PACKAGE), force)
    }

    @Test
    fun silentWorkerUsesDirectAppProcessWithClasspathPropertyAndZeroShell() {
        val apk = "/data/app/~~abc123==/io.github.fluxolo.rustaabridge-XYZ==/base.apk"
        val argv = HeadUnitAutoStart.Cmd.silentWorker(
            apk,
            "start",
            0,
            HeadUnitAutoStart.AA_PACKAGE,
            HeadUnitAutoStart.DEFAULT_SERVICE_CLASS,
            skipDirectAm = true,
        ).argv
        assertEquals("/system/bin/app_process", argv[0])
        assertEquals("-Djava.class.path=$apk", argv[1])
        assertEquals("/system/bin", argv[2])
        assertEquals("--nice-name=autoforge:hu", argv[3])
        assertEquals(HeadUnitShellWorker::class.java.name, argv[4])
        assertEquals("start", argv[5])
        assertEquals("skip_am", argv[8])
        assertFalse(argv.any { it.contains("/sh") })

        val dmArgv = HeadUnitAutoStart.Cmd.silentWorker(
            apk,
            "start",
            0,
            HeadUnitAutoStart.AA_PACKAGE,
            HeadUnitAutoStart.DEFAULT_SERVICE_CLASS,
            skipDirectAm = true,
            preferDm = true,
        ).argv
        assertEquals("prefer_dm", dmArgv[9])
        assertFalse(dmArgv.any { it.contains("/sh") })
    }

    @Test(expected = IllegalArgumentException::class)
    fun silentWorkerRejectsShellMetacharactersInApkPath() {
        HeadUnitAutoStart.Cmd.silentWorker(
            "/data/app/evil;id;.apk",
            "start",
            0,
            HeadUnitAutoStart.AA_PACKAGE,
            HeadUnitAutoStart.DEFAULT_SERVICE_CLASS,
            false,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun pmEnableRejectsArbitraryThirdPartyPackages() {
        HeadUnitAutoStart.Cmd.pmDisableUser(0, "com.android.settings")
    }

    @Test
    fun betterAutoPackageSwitchingCommandsAreAllowlisted() {
        val dis = HeadUnitAutoStart.Cmd.pmDisableUser(0, HeadUnitAutoStart.AA_PACKAGE).argv
        val ena = HeadUnitAutoStart.Cmd.pmEnable(0, HeadUnitAutoStart.BETTERAUTO_PACKAGE).argv
        assertEquals(listOf("/system/bin/pm", "disable-user", "--user", "0", HeadUnitAutoStart.AA_PACKAGE), dis)
        assertEquals(listOf("/system/bin/pm", "enable", "--user", "0", HeadUnitAutoStart.BETTERAUTO_PACKAGE), ena)
    }

    @Test
    fun powerSavingAndUsbGadgetRecoveryCommandsAreAllowlistedWithoutShell() {
        val psOff = HeadUnitAutoStart.Cmd.setLowPowerMode(false).argv
        val psOn = HeadUnitAutoStart.Cmd.setLowPowerMode(true).argv
        val cmdOff = HeadUnitAutoStart.Cmd.cmdPowerSetMode(false).argv
        val usbReset = HeadUnitAutoStart.Cmd.svcUsbResetGadget().argv
        val usbState = HeadUnitAutoStart.Cmd.getPropUsbState().argv

        assertEquals(listOf("/system/bin/settings", "put", "global", "low_power", "0"), psOff)
        assertEquals(listOf("/system/bin/settings", "put", "global", "low_power", "1"), psOn)
        assertEquals(listOf("/system/bin/cmd", "power", "set-mode", "0"), cmdOff)
        assertEquals(listOf("/system/bin/svc", "usb", "resetUsbGadget"), usbReset)
        assertEquals(listOf("/system/bin/getprop", "sys.usb.state"), usbState)
        for (argv in listOf(psOff, psOn, cmdOff, usbReset, usbState)) {
            assertFalse(argv.any { it.contains("/sh") })
        }
    }
}
