package dev.caraalink.update

import android.app.AlertDialog
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.caraalink.BuildConfig
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.nativebridge.NativeBridge
import dev.caraalink.settings.AppSettings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Checks `FluXolo/AutoForge` latest tagged Release for a newer build,
 * verifies the downloaded APK's package ID, version code, and signing certificate
 * against the installed app, and installs either silently via Shizuku (if opted in)
 * or via Android's standard installer prompt.
 */
object UpdateChecker {

    private const val OWNER = "FluXolo"
    private const val REPO = "AutoForge"
    private const val CHANNEL_ID = "app_updates"
    private const val NOTIFICATION_ID = 4

    private data class UpdateInfo(val title: String, val htmlUrl: String, val apkUrl: String?)

    private fun logger(context: Context) = DiagnosticLogger(context, "update-checker")

    fun checkIfDue(context: Context) {
        if (!AppSettings.updateAutoCheck(context)) return
        checkNow(context, manual = false)
    }

    fun checkNow(context: Context, manual: Boolean) {
        Thread({
            val result = runCatching { checkLatestRelease() }
            val outcome = result.getOrNull()
            logger(context).log("update check: ${result.exceptionOrNull() ?: outcome ?: "up to date"}")
            Handler(Looper.getMainLooper()).post {
                when {
                    result.isFailure -> if (manual) toast(context, "Update check failed: ${result.exceptionOrNull()?.message}")
                    outcome != null -> promptUpdate(context, outcome)
                    manual -> toast(context, "Already on the latest release")
                }
            }
        }, "UpdateChecker").start()
    }

    private fun checkLatestRelease(): UpdateInfo? {
        val body = get("https://api.github.com/repos/$OWNER/$REPO/releases/latest") ?: return null
        val parsed = NativeBridge.parseLatestReleaseJson(body, BuildConfig.VERSION_NAME) ?: return null
        val json = JSONObject(parsed)
        val apkUrl = json.optString("apkUrl").takeIf { it.isNotEmpty() && !json.isNull("apkUrl") }
        return UpdateInfo(json.getString("title"), json.getString("releaseUrl"), apkUrl)
    }

    private fun get(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        return try {
            when (conn.responseCode) {
                in 200..299 -> conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                404 -> null
                else -> error("HTTP ${conn.responseCode}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun toast(context: Context, text: String) =
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    private fun promptUpdate(context: Context, info: UpdateInfo) {
        notify(context, info)
        val activity = context as? android.app.Activity ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
            .setTitle(info.title)
            .setMessage(
                if (info.apkUrl != null) "Download and install now?" else "No APK attached to this release -- opening its GitHub page instead.",
            )
            .setPositiveButton("Download") { _, _ ->
                if (info.apkUrl != null) downloadAndInstall(context, info.apkUrl, info.title) else openPage(context, info.htmlUrl)
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun openPage(context: Context, url: String) =
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun downloadAndInstall(context: Context, apkUrl: String, title: String) {
        if (!NativeBridge.isAllowedUpdateUrl(apkUrl)) {
            logger(context).log("rejected untrusted update URL: $apkUrl")
            toast(context, "Untrusted update download URL")
            return
        }
        val appContext = context.applicationContext
        val dir = File(appContext.getExternalFilesDir(null), "updates").apply { mkdirs() }
        val dest = File(dir, "update.apk")
        dest.delete()
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle(title)
            .setDescription("Downloading AutoForge update")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(dest))
        val manager = appContext.getSystemService(DownloadManager::class.java)
        val id = manager.enqueue(request)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                appContext.unregisterReceiver(this)
                val status = manager.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                    if (c.moveToFirst()) c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) else -1
                }
                if (status != DownloadManager.STATUS_SUCCESSFUL || !dest.exists()) {
                    toast(appContext, "Update download failed")
                    return
                }
                Thread({
                    val check = verifyDownloadedApk(appContext, dest)
                    if (check != null) {
                        logger(appContext).log("rejected downloaded update APK: $check")
                        dest.delete()
                        Handler(Looper.getMainLooper()).post { toast(appContext, "Update rejected: $check") }
                        return@Thread
                    }
                    if (HeadUnitAutoStart.shizukuInstallReady(appContext)) {
                        val out = HeadUnitAutoStart.installApk(appContext, dest)
                        logger(appContext).log("Shizuku install output: $out")
                        if (out.contains("Success", ignoreCase = true)) {
                            Handler(Looper.getMainLooper()).post { toast(appContext, "Update installed") }
                            return@Thread
                        }
                    }
                    Handler(Looper.getMainLooper()).post { launchSystemInstaller(appContext, dest) }
                }, "UpdateVerifyInstall").start()
            }
        }
        ContextCompat.registerReceiver(
            appContext, receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED,
        )
        logger(appContext).log("downloading update APK from $apkUrl")
    }

    private fun launchSystemInstaller(appContext: Context, dest: File) {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", dest)
        val install = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        appContext.startActivity(install)
    }

    /**
     * Returns null when valid, else a human-readable rejection reason:
     * requires matching package name, strictly newer versionCode, and matching signing cert digest.
     */
    @Suppress("DEPRECATION")
    private fun verifyDownloadedApk(context: Context, apk: File): String? {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: return "invalid APK archive"
        if (archive.packageName != context.packageName) {
            return "package mismatch (${archive.packageName})"
        }
        val current = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
            ?: return "unable to read installed package"
        if (archive.longVersionCode <= current.longVersionCode) {
            return "versionCode ${archive.longVersionCode} is not newer than ${current.longVersionCode}"
        }
        val expectedDigests = signerDigests(current)
        val archiveDigests = signerDigests(archive)
        if (expectedDigests.isEmpty() || archiveDigests.isEmpty() || expectedDigests != archiveDigests) {
            return "signing certificate mismatch"
        }
        return null
    }

    private fun signerDigests(info: android.content.pm.PackageInfo): Set<String> {
        val signers = info.signingInfo?.apkContentsSigners ?: return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return signers.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun notify(context: Context, info: UpdateInfo) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val intent = Intent(context, context.javaClass).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pendingIntent = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(dev.caraalink.R.drawable.ic_stat_bridge)
            .setContentTitle(info.title)
            .setSubText(context.getString(dev.caraalink.R.string.made_by))
            .setContentText("Tap to download and install")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }
}
