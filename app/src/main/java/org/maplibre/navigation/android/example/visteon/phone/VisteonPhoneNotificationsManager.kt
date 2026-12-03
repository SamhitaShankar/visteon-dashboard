package org.maplibre.navigation.android.example.visteon.phone

import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single mobile phone notification item displayed in the dedicated Notifications section.
 */
data class PhoneNotificationItem(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val message: String,
    val timestampMs: Long
)

/**
 * Reactive state for the dedicated mobile Notifications section (strictly separate from Calls).
 */
data class PhoneNotificationsUiState(
    val hasNotificationAccess: Boolean = false,
    val items: List<PhoneNotificationItem> = emptyList(),
    val lastUpdatedMs: Long = System.currentTimeMillis()
)

/**
 * Dedicated observer for general mobile phone notifications.
 * - Reuses [VisteonNotificationListenerService] without altering Day 5A or Media logic.
 * - Strictly excludes call notifications (CATEGORY_CALL) and media transport controls so
 *   Calls and Notifications remain cleanly separated.
 * - Captures application name, title, message, and timestamp.
 */
object VisteonPhoneNotificationsManager : VisteonNotificationListenerService.NotificationEventObserver {

    const val MAX_ITEMS = 30

    private val _state = MutableStateFlow(PhoneNotificationsUiState())
    val state: StateFlow<PhoneNotificationsUiState> = _state.asStateFlow()

    private val initialized = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private val itemsByKey = LinkedHashMap<String, PhoneNotificationItem>()

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (initialized.compareAndSet(false, true)) {
            VisteonNotificationListenerService.registerObserver(this)
            Timber.d("VisteonPhoneNotificationsManager initialized")
        }
        refreshPermissionStatus()
    }

    fun refreshPermissionStatus() {
        val ctx = appContext ?: return
        val hasAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx)
        synchronized(this) {
            if (!hasAccess) {
                itemsByKey.clear()
            }
            publishLocked(hasAccess)
        }
    }

    fun clearDisplayList() {
        val hasAccess = appContext?.let { VisteonNotificationListenerService.hasNotificationAccess(it) } ?: false
        synchronized(this) {
            itemsByKey.clear()
            publishLocked(hasAccess)
        }
    }

    override fun onListenerConnected(existingActiveKeys: Collection<String>) {
        refreshPermissionStatus()
    }

    override fun onListenerDisconnected() {
        refreshPermissionStatus()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val ctx = appContext ?: return
        val notification = sbn.notification ?: return
        if (shouldExcludeFromGeneralNotifications(sbn.packageName, notification, ctx.packageName)) {
            return
        }

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val message = bigText.ifEmpty { text }

        if (title.isEmpty() && message.isEmpty()) return

        val appName = resolveAppLabel(ctx, sbn.packageName)
        val item = PhoneNotificationItem(
            key = sbn.key,
            packageName = sbn.packageName,
            appName = appName,
            title = title.ifEmpty { appName },
            message = message.ifEmpty { "(No message body)" },
            timestampMs = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        )

        synchronized(this) {
            itemsByKey.remove(item.key)
            itemsByKey[item.key] = item
            while (itemsByKey.size > MAX_ITEMS) {
                val oldestKey = itemsByKey.keys.firstOrNull() ?: break
                itemsByKey.remove(oldestKey)
            }
            publishLocked(VisteonNotificationListenerService.hasNotificationAccess(ctx))
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val ctx = appContext ?: return
        synchronized(this) {
            if (itemsByKey.remove(sbn.key) != null) {
                publishLocked(VisteonNotificationListenerService.hasNotificationAccess(ctx))
            }
        }
    }

    private fun publishLocked(hasAccess: Boolean) {
        _state.value = PhoneNotificationsUiState(
            hasNotificationAccess = hasAccess,
            items = itemsByKey.values.toList().asReversed(),
            lastUpdatedMs = System.currentTimeMillis()
        )
    }

    private fun resolveAppLabel(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString().ifBlank { packageName }
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        } catch (_: Exception) {
            packageName
        }
    }

    /**
     * Pure filter keeping Calls (CATEGORY_CALL), media controls (CATEGORY_TRANSPORT),
     * group summaries, and our own app's foreground service out of the general Notifications section.
     */
    fun shouldExcludeFromGeneralNotifications(
        packageName: String,
        category: String?,
        flags: Int,
        selfPackageName: String
    ): Boolean {
        if (packageName == selfPackageName) return true
        if (category == Notification.CATEGORY_CALL) return true
        if (category == Notification.CATEGORY_TRANSPORT) return true
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return true
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0 && category == Notification.CATEGORY_SERVICE) return true
        return false
    }

    private fun shouldExcludeFromGeneralNotifications(
        packageName: String,
        notification: Notification,
        selfPackageName: String
    ): Boolean {
        return shouldExcludeFromGeneralNotifications(
            packageName = packageName,
            category = notification.category,
            flags = notification.flags,
            selfPackageName = selfPackageName
        )
    }
}
