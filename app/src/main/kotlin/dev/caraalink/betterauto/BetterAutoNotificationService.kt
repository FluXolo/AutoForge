package dev.caraalink.betterauto

import android.app.Notification
import android.media.session.MediaSessionManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Optional, user-opt-in Notification & Media listener for AutoForge's Built-in BetterAuto Cockpit.
 *
 * Disabled until the user explicitly grants Notification Access in Android Settings.
 * Keeps active messaging notifications strictly in RAM inside [BetterAutoState] (never logged to disk).
 */
class BetterAutoNotificationService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        BetterAutoState.setNotifDismissHook { key -> runCatching { cancelNotification(key) } }
        refreshAll()
    }

    override fun onListenerDisconnected() {
        BetterAutoState.setNotifDismissHook(null)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshAll()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshAll()
    }

    private fun refreshAll() {
        runCatching {
            val active = activeNotifications.orEmpty()
            val mapped = active
                .asSequence()
                .filter { sbn ->
                    val pkg = sbn.packageName
                    pkg != packageName && !sbn.isOngoing &&
                        (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
                }
                .mapNotNull { sbn -> toCarItem(sbn) }
                .sortedByDescending { it.timestampMs }
                .take(15)
                .toList()
            BetterAutoState.updateNotifications(mapped)
        }
        runCatching {
            val msm = getSystemService(MediaSessionManager::class.java) ?: return
            val cn = android.content.ComponentName(this, BetterAutoNotificationService::class.java)
            BetterAutoState.bindBestController(msm.getActiveSessions(cn), applicationContext)
        }
    }

    private fun toCarItem(sbn: StatusBarNotification): CarNotifItem? {
        val notif = sbn.notification ?: return null
        val extras = notif.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return null

        val cat = notif.category
        val replyPair = findReplyAction(notif)
        val isInteresting = replyPair != null ||
            cat == Notification.CATEGORY_MESSAGE ||
            cat == Notification.CATEGORY_EMAIL ||
            cat == Notification.CATEGORY_CALL ||
            cat == Notification.CATEGORY_EVENT ||
            cat == Notification.CATEGORY_REMINDER ||
            sbn.packageName in MESSAGING_PACKAGES
        if (!isInteresting) return null

        val appName = runCatching {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(sbn.packageName.substringAfterLast('.'))

        return CarNotifItem(
            key = sbn.key,
            appName = appName,
            packageName = sbn.packageName,
            sender = title.ifEmpty { appName },
            text = text,
            timestampMs = sbn.postTime,
            canReply = replyPair != null,
            replyAction = replyPair?.first,
            remoteInput = replyPair?.second,
        )
    }

    private fun findReplyAction(notif: Notification): Pair<android.app.PendingIntent, android.app.RemoteInput>? {
        val actions = notif.actions ?: return null
        for (act in actions) {
            val pi = act.actionIntent ?: continue
            val ri = act.remoteInputs?.firstOrNull() ?: continue
            return pi to ri
        }
        return null
    }

    private companion object {
        val MESSAGING_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.facebook.orca",
            "com.instagram.android",
            "org.thoughtcrime.securesms",
            "com.discord",
            "com.viber.voip",
        )
    }
}
