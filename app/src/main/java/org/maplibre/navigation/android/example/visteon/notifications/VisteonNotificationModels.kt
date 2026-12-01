package org.maplibre.navigation.android.example.visteon.notifications

enum class SupportedAppCategory(val displayName: String) {
    SMS("SMS"),
    WHATSAPP("WhatsApp"),
    INSTAGRAM("Instagram"),
    PHONE_CALL("Phone"),
    UNKNOWN("Other")
}

enum class NotificationEventType {
    MESSAGE,
    CALL_ALERT,
    CALL_UPDATE,
    REMOVED,
    SYNC_CLEAR
}

enum class NotificationPriority {
    HIGH_CALL,
    NORMAL_MESSAGE
}

enum class NotificationPrivacyMode(val displayName: String) {
    SENDER_AND_PREVIEW("Sender + Preview"),
    SENDER_ONLY("Sender Only"),
    APP_ONLY("App Only")
}

enum class NotificationSoundMode(val displayName: String) {
    ORIGINAL_APP_SOUND("Original App Sound"),
    SILENT_DASHBOARD("Silent Dashboard")
}

data class VisteonNotificationPreferences(
    val smsEnabled: Boolean = true,
    val whatsappEnabled: Boolean = true,
    val instagramEnabled: Boolean = true,
    val internetCallsEnabled: Boolean = true,
    val privacyMode: NotificationPrivacyMode = NotificationPrivacyMode.SENDER_AND_PREVIEW,
    val popupDurationSec: Int = DEFAULT_POPUP_DURATION_SEC,
    val soundMode: NotificationSoundMode = NotificationSoundMode.ORIGINAL_APP_SOUND,
    val historyEnabled: Boolean = true
) {
    fun normalized(): VisteonNotificationPreferences {
        val validDuration = if (popupDurationSec in ALLOWED_POPUP_DURATIONS_SEC) {
            popupDurationSec
        } else {
            DEFAULT_POPUP_DURATION_SEC
        }
        return if (validDuration == popupDurationSec) this else copy(popupDurationSec = validDuration)
    }

    companion object {
        const val DEFAULT_POPUP_DURATION_SEC = 5
        val ALLOWED_POPUP_DURATIONS_SEC = listOf(3, 5, 10)
    }
}

/**
 * Immutable notification/call event exposed to UI and Bluetooth serialization.
 * Raw private system keys are stored transiently for lifecycle matching and never
 * serialized or written to unrestricted logs.
 */
data class VisteonNotificationEvent(
    val eventId: String,
    val systemKeyHash: String,
    val packageName: String,
    val appName: String,
    val appCategory: SupportedAppCategory,
    val eventType: NotificationEventType,
    val priority: NotificationPriority,
    val sender: String? = null,
    val preview: String? = null,
    val groupName: String? = null,
    val callState: String? = null,
    val timestampMs: Long,
    val expiresAtMs: Long? = null,
    val isSimulated: Boolean = false
) {
    fun isExpiredAt(nowMs: Long): Boolean {
        val exp = expiresAtMs ?: return false
        return nowMs >= exp
    }
}

data class VisteonNotificationCounters(
    val postedReceived: Long = 0L,
    val acceptedEvents: Long = 0L,
    val filteredOut: Long = 0L,
    val duplicatesSuppressed: Long = 0L,
    val expiredEvents: Long = 0L,
    val removedBySystem: Long = 0L,
    val dismissedLocally: Long = 0L
)

data class VisteonNotificationState(
    val hasNotificationAccess: Boolean = false,
    val preferences: VisteonNotificationPreferences = VisteonNotificationPreferences(),
    val activeCall: VisteonNotificationEvent? = null,
    val activeMessage: VisteonNotificationEvent? = null,
    val history: List<VisteonNotificationEvent> = emptyList(),
    val isPhoneSilentOrDnd: Boolean = false,
    val lastSystemEventOp: String? = null,
    val lastChangedEvent: VisteonNotificationEvent? = null,
    val counters: VisteonNotificationCounters = VisteonNotificationCounters(),
    val timestampMs: Long = System.currentTimeMillis()
) {
    /**
     * Highest-priority active alert currently visible/relevant to the dashboard:
     * incoming calls take precedence over normal messages.
     */
    fun primaryActiveAlert(nowMs: Long = System.currentTimeMillis()): VisteonNotificationEvent? {
        val call = activeCall?.takeUnless { it.isExpiredAt(nowMs) }
        if (call != null) return call
        return activeMessage?.takeUnless { it.isExpiredAt(nowMs) }
    }
}

object NotificationPrivacyFilter {
    const val MAX_SENDER_CHARS = 64
    const val MAX_GROUP_CHARS = 48
    const val MAX_PREVIEW_CHARS = 120

    fun apply(
        event: VisteonNotificationEvent,
        mode: NotificationPrivacyMode
    ): VisteonNotificationEvent {
        return when (mode) {
            NotificationPrivacyMode.SENDER_AND_PREVIEW -> event.copy(
                sender = truncateClean(event.sender, MAX_SENDER_CHARS),
                groupName = truncateClean(event.groupName, MAX_GROUP_CHARS),
                preview = truncateClean(event.preview, MAX_PREVIEW_CHARS)
            )
            NotificationPrivacyMode.SENDER_ONLY -> event.copy(
                sender = truncateClean(event.sender, MAX_SENDER_CHARS),
                groupName = truncateClean(event.groupName, MAX_GROUP_CHARS),
                preview = null
            )
            NotificationPrivacyMode.APP_ONLY -> event.copy(
                sender = null,
                groupName = null,
                preview = null
            )
        }
    }

    private fun truncateClean(raw: String?, maxChars: Int): String? {
        val clean = raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() } ?: return null
        return if (clean.length <= maxChars) clean else clean.take(maxChars - 1).trimEnd() + "…"
    }
}
