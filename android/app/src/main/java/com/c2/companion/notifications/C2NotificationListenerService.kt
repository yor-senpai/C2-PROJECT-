package com.c2.companion.notifications

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.c2.companion.accessibility.RestrictedAppGate
import com.c2.companion.accessibility.SecretPatterns

data class C2NotificationBrief(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val snippet: String,
    val postedAtMs: Long,
    val isClearable: Boolean,
)

/**
 * Optional notification event sense modeled after AURA's AuraNotificationListenerService.
 * Uses zero RAM unless the user explicitly enables Notification Access in Android Settings,
 * skips C2's own notifications, filters restricted banking/auth apps, and redacts secrets.
 */
class C2NotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        current = this
    }

    override fun onListenerDisconnected() {
        if (current === this) current = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    fun readRecentBriefs(userBlockedPackages: Set<String> = emptySet(), maxCount: Int = 12): List<C2NotificationBrief> {
        val list = runCatching { activeNotifications?.toList() }.getOrNull().orEmpty()
        val pm = packageManager
        val ownPkg = packageName
        return list
            .asSequence()
            .filter { it.packageName != ownPkg }
            .filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            .filterNot { RestrictedAppGate.isRestrictedPackage(it.packageName, userBlockedPackages) }
            .sortedByDescending { it.postTime }
            .take(maxCount)
            .map { sbn ->
                val extras = sbn.notification.extras
                val appLabel = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
                }.getOrDefault(sbn.packageName)
                val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                C2NotificationBrief(
                    key = sbn.key,
                    packageName = sbn.packageName,
                    appName = appLabel,
                    title = SecretPatterns.redact(title).take(80),
                    snippet = SecretPatterns.redact(text).take(140),
                    postedAtMs = sbn.postTime,
                    isClearable = sbn.isClearable,
                )
            }
            .toList()
    }

    companion object {
        @Volatile
        var current: C2NotificationListenerService? = null
            private set

        fun isPermissionGranted(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
            val target = ComponentName(context, C2NotificationListenerService::class.java).flattenToString()
            return flat.contains(target) || current != null
        }
    }
}
