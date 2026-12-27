package dev.caraalink.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import dev.caraalink.MainActivity
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.settings.AppSettings

/**
 * Android 8+ (API 26+) blocks manifest-declared implicit `ACTION_POWER_CONNECTED`
 * broadcasts when the app process is not running.
 *
 * This persisted [JobService] with `setRequiresCharging(true)` guarantees the OS
 * wakes a Spare Phone (`CAR_DONGLE`) the instant car ignition powers the USB port,
 * even after days parked or a full reboot — zero root required.
 */
class DonglePowerWakeJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        val log = DiagnosticLogger(app, "car-wake")
        if (AppSettings.deviceRole(app) == AppSettings.DeviceRole.CAR_DONGLE &&
            AppSettings.autoPilotEnabled(app) &&
            AppSettings.dongleAutoWakeOnPower(app)
        ) {
            log.log("JobScheduler charging trigger fired -> waking Spare Phone Car Dongle")
            runCatching {
                app.startForegroundService(
                    Intent(app, UsbLinkForegroundService::class.java)
                        .setAction(UsbLinkForegroundService.ACTION_START_AUTOPILOT_DONGLE),
                )
            }.onFailure { log.log("JobScheduler FGS wake failed: ${it.message}") }
            runCatching { MainActivity.probeAttachedUsbAccessory(app, acceptAny = false) }
        }
        jobFinished(params, false)
        // Re-arm for the next ignition cycle (with a short debounce so we don't spin while charging).
        scheduleNext(app, minLatencyMs = 60_000L)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 0xAF02

        /** Syncs the persisted charging wake job with the current device role and settings. */
        fun sync(context: Context) {
            val app = context.applicationContext
            val want = AppSettings.deviceRole(app) == AppSettings.DeviceRole.CAR_DONGLE &&
                AppSettings.autoPilotEnabled(app) &&
                AppSettings.dongleAutoWakeOnPower(app)
            if (want) {
                scheduleNext(app, minLatencyMs = 0L)
            } else {
                cancel(app)
            }
        }

        private fun scheduleNext(context: Context, minLatencyMs: Long) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, DonglePowerWakeJobService::class.java))
                .setRequiresCharging(true)
                .setPersisted(true)
                .apply { if (minLatencyMs > 0L) setMinimumLatency(minLatencyMs) }
                .build()
            runCatching { js.schedule(info) }
        }

        fun cancel(context: Context) {
            runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
        }
    }
}
