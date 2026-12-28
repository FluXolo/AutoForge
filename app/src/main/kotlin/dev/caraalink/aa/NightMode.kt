package dev.caraalink.aa

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.Location
import android.location.LocationManager
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import java.util.Calendar

/** Day/night for AA's night-mode sensor, delegating solar math to Rust `aa-proto`. */
object NightMode {

    fun current(context: Context): Boolean? = when (AppSettings.nightModePref(context)) {
        AppSettings.NightModePref.ALWAYS_DARK -> true
        AppSettings.NightModePref.ALWAYS_LIGHT -> false
        AppSettings.NightModePref.FOLLOW_PHONE ->
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        AppSettings.NightModePref.AUTO_SOLAR_AMBIENT ->
            DayNightController.evaluateSnapshot(context).isNight
        AppSettings.NightModePref.AUTO_SOLAR ->
            lastLocation(context)?.let { isNight(it.latitude, it.longitude, System.currentTimeMillis()) }
                ?: isNightByClock()
    }

    private fun isNightByClock(): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour >= 19 || hour < 6
    }

    private fun lastLocation(context: Context): Location? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val lm = context.getSystemService(LocationManager::class.java)
        return try {
            lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        } catch (e: SecurityException) {
            null
        }
    }

    /** Sun below the standard sunset altitude (-0.833°), calculated in Rust. */
    fun isNight(latitude: Double, longitude: Double, epochMillis: Long): Boolean =
        NativeBridge.isNightMode(latitude, longitude, epochMillis)
}
