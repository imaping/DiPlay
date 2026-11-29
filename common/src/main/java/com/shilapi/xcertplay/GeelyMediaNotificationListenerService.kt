package com.shilapi.xcertplay

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.shilapi.xcertplay.ext.geely.cluster.GeelyVehicleMediaObserver

/**
 * Lightweight NotificationListenerService enabling:
 * 1. Authorized [android.media.session.MediaSessionManager.getActiveSessions] access for NetEase
 *    Cloud Music, QQ Music, Bluetooth AVRCP, and other head-unit music apps.
 * 2. Fallback album artwork icons from media notifications.
 *
 * Intentionally kept in the root `com.shilapi.xcertplay` package so its [ComponentName] stays
 * stable across APK upgrades and existing users do not lose granted notification listener access.
 */
class GeelyMediaNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        GeelyVehicleMediaObserver.onNotificationListenerConnected(applicationContext)
        runCatching {
            activeNotifications?.forEach { sbn ->
                GeelyVehicleMediaObserver.onNotificationPosted(applicationContext, sbn)
            }
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        GeelyVehicleMediaObserver.onNotificationListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        GeelyVehicleMediaObserver.onNotificationPosted(applicationContext, sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        GeelyVehicleMediaObserver.onNotificationRemoved(sbn)
    }

    companion object {
        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, GeelyMediaNotificationListenerService::class.java)

        fun isEnabled(context: Context): Boolean {
            val flat = runCatching {
                Settings.Secure.getString(
                    context.applicationContext.contentResolver,
                    "enabled_notification_listeners",
                )
            }.getOrNull().orEmpty()
            if (flat.isBlank()) return false
            val target = componentName(context)
            return flat.split(':').any { entry ->
                val cn = ComponentName.unflattenFromString(entry.trim())
                cn != null && cn.packageName == target.packageName && cn.className == target.className
            }
        }
    }
}
