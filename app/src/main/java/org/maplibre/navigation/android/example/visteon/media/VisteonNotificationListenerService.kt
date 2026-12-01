package org.maplibre.navigation.android.example.visteon.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Shared NotificationListenerService enabling Android MediaSessionManager access in Day 4
 * and structured cleanly for future Day 5 SMS/WhatsApp/Instagram/Call notifications.
 */
class VisteonNotificationListenerService : NotificationListenerService() {

    interface NotificationEventObserver {
        fun onNotificationPosted(sbn: StatusBarNotification)
        fun onNotificationRemoved(sbn: StatusBarNotification)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Timber.i("VisteonNotificationListenerService connected")
        VisteonMediaManager.onNotificationAccessChanged()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Timber.w("VisteonNotificationListenerService disconnected")
        VisteonMediaManager.onNotificationAccessChanged()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        observers.forEach { observer ->
            runCatching { observer.onNotificationPosted(sbn) }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        observers.forEach { observer ->
            runCatching { observer.onNotificationRemoved(sbn) }
        }
    }

    companion object {
        private val observers = CopyOnWriteArraySet<NotificationEventObserver>()

        fun registerObserver(observer: NotificationEventObserver) {
            observers.add(observer)
        }

        fun unregisterObserver(observer: NotificationEventObserver) {
            observers.remove(observer)
        }

        fun componentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, VisteonNotificationListenerService::class.java)
        }

        fun hasNotificationAccess(context: Context): Boolean {
            return NotificationManagerCompat
                .getEnabledListenerPackages(context.applicationContext)
                .contains(context.packageName)
        }

        fun createNotificationAccessSettingsIntent(): Intent {
            return Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
