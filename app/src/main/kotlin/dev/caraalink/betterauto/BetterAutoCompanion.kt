package dev.caraalink.betterauto

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import dev.caraalink.aa.HeadUnitAutoStart

/**
 * Companion integration for Simone Luconi's standalone BetterAuto APK
 * (`com.simoneluconi.betterauto`, https://github.com/simoneluconi/BetterAuto, GPL-3.0).
 *
 * Because AutoForge's Rust AAP receiver accepts self-signed phone TLS certificates,
 * BetterAuto can project onto ANY QDriveLink / CarbitLink head unit (including factory
 * cars like the Geely Emgrand that normally refuse BetterAuto's development certificate).
 */
object BetterAutoCompanion {

    const val PACKAGE_NAME = HeadUnitAutoStart.BETTERAUTO_PACKAGE
    const val REPO_URL = "https://github.com/simoneluconi/BetterAuto"
    const val RELEASES_URL = "https://github.com/simoneluconi/BetterAuto/releases/latest"

    data class InstallStatus(
        val installed: Boolean,
        val enabled: Boolean,
        val versionName: String?,
        val androidAutoEnabled: Boolean,
    )

    fun inspect(context: Context): InstallStatus {
        val pm = context.packageManager
        val baInfo = runCatching { pm.getPackageInfo(PACKAGE_NAME, 0) }.getOrNull()
        val baEnabled = baInfo != null && runCatching {
            val state = pm.getApplicationEnabledSetting(PACKAGE_NAME)
            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER &&
                baInfo.applicationInfo?.enabled != false
        }.getOrDefault(false)

        val aaInfo = runCatching { pm.getPackageInfo(HeadUnitAutoStart.AA_PACKAGE, 0) }.getOrNull()
        val aaEnabled = aaInfo != null && runCatching {
            val state = pm.getApplicationEnabledSetting(HeadUnitAutoStart.AA_PACKAGE)
            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER &&
                aaInfo.applicationInfo?.enabled != false
        }.getOrDefault(false)

        return InstallStatus(
            installed = baInfo != null,
            enabled = baEnabled,
            versionName = baInfo?.versionName,
            androidAutoEnabled = aaEnabled,
        )
    }

    fun openReleasesPage(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun launchApp(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * Switches active USB/AAP responder between BetterAuto and Google Android Auto via Shizuku
     * (`pm enable` / `pm disable-user`, preserving all user data — same as BetterAuto's toggle-aa.ps1).
     */
    fun switchActiveAppViaShizuku(context: Context, preferBetterAuto: Boolean): Boolean {
        if (!HeadUnitAutoStart.isShizukuReady()) return false
        return if (preferBetterAuto) {
            val ok1 = HeadUnitAutoStart.setProjectionAppEnabled(context, PACKAGE_NAME, enable = true)
            val ok2 = HeadUnitAutoStart.setProjectionAppEnabled(context, HeadUnitAutoStart.AA_PACKAGE, enable = false)
            ok1 && ok2
        } else {
            val ok1 = HeadUnitAutoStart.setProjectionAppEnabled(context, HeadUnitAutoStart.AA_PACKAGE, enable = true)
            val ok2 = HeadUnitAutoStart.setProjectionAppEnabled(context, PACKAGE_NAME, enable = false)
            ok1 && ok2
        }
    }
}
