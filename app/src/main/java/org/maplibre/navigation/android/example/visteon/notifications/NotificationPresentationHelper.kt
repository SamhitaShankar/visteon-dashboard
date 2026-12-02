package org.maplibre.navigation.android.example.visteon.notifications

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure Kotlin formatting and label resolution helpers for user-facing notification surfaces.
 * Internal package identifiers remain untouched on [VisteonNotificationEvent.packageName]
 * for protocol serialization and developer diagnostics.
 */
object NotificationPresentationHelper {

    private val packageSuffixRegex = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+){1,}$")

    /**
     * Resolves a human-readable application name for normal UI surfaces.
     * Rejects blank values and raw reverse-domain package identifiers (for example
     * `com.android.dialer` or `com.google.android.apps.messaging`) in favor of readable labels.
     */
    fun resolveFriendlyAppName(
        category: SupportedAppCategory,
        packageName: String,
        resolvedPmLabel: String?
    ): String {
        val candidate = resolvedPmLabel?.trim().orEmpty()
        val looksLikeRawPackage = candidate.isNotEmpty() && (
            candidate.equals(packageName.trim(), ignoreCase = true) ||
                (!candidate.contains(' ') && packageSuffixRegex.matches(candidate))
            )
        if (candidate.isNotEmpty() && !looksLikeRawPackage) {
            return candidate
        }

        val lowerPkg = packageName.lowercase(Locale.US)
        return when {
            lowerPkg.contains("whatsapp") -> SupportedAppCategory.WHATSAPP.displayName
            lowerPkg.contains("instagram") -> SupportedAppCategory.INSTAGRAM.displayName
            lowerPkg.contains("dialer") ||
                lowerPkg.contains("telecom") ||
                lowerPkg.contains("incallui") ||
                lowerPkg.contains("phone") -> SupportedAppCategory.PHONE_CALL.displayName
            lowerPkg.contains("messaging") ||
                lowerPkg.contains("mms") ||
                lowerPkg.contains("sms") -> "Messages"
            category == SupportedAppCategory.SMS -> "Messages"
            category != SupportedAppCategory.UNKNOWN -> category.displayName
            else -> "Notification"
        }
    }

    /**
     * Formats an event arrival timestamp in fixed device-local 24-hour `HH:mm` format.
     * Prepends a compact `dd MMM` date when the event occurred on an earlier local calendar day.
     */
    fun formatFixedTimestamp(
        timestampMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.US
    ): String {
        if (timestampMs <= 0L) return "--:--"
        val eventCal = Calendar.getInstance(timeZone, locale).apply { timeInMillis = timestampMs }
        val nowCal = Calendar.getInstance(timeZone, locale).apply { timeInMillis = nowMs }
        val sameDay = eventCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
            eventCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)

        val pattern = if (sameDay) "HH:mm" else "dd MMM HH:mm"
        return SimpleDateFormat(pattern, locale).apply {
            this.timeZone = timeZone
        }.format(Date(timestampMs))
    }

    /**
     * Converts internal call state strings into user-facing labels.
     */
    fun formatCallStatusLabel(callState: String?): String {
        return when (callState?.trim()?.uppercase(Locale.US)) {
            "RINGING", "INCOMING" -> "Ringing"
            "ONGOING", "ACTIVE", "IN_CALL", "ANSWERED" -> "In call"
            "ENDED", "DISCONNECTED", "COMPLETED" -> "Call ended"
            "MISSED" -> "Missed call"
            "DECLINED", "REJECTED" -> "Declined"
            "CANCELLED" -> "Call cancelled"
            null, "" -> "Incoming call"
            else -> {
                val raw = callState.trim()
                if (raw == raw.uppercase(Locale.US)) {
                    raw.lowercase(Locale.US).replace('_', ' ')
                        .replaceFirstChar { it.titlecase(Locale.US) }
                } else {
                    raw
                }
            }
        }
    }

    /**
     * Builds the compact status/preview line for a notification across Home, Notifications, and banners.
     */
    fun formatNotificationBody(
        event: VisteonNotificationEvent,
        privacyMode: NotificationPrivacyMode
    ): String {
        val isCallEvent = event.eventType == NotificationEventType.CALL_ALERT ||
            event.eventType == NotificationEventType.CALL_UPDATE ||
            !event.callState.isNullOrBlank()
        return when {
            isCallEvent -> formatCallStatusLabel(event.callState)
            !event.preview.isNullOrBlank() -> event.preview
            else -> privacyMode.displayName
        }
    }
}
