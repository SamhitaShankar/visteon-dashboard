package org.maplibre.navigation.android.example.visteon.notifications

import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin structured notification input (adapted from Android StatusBarNotification extras)
 * enabling deterministic unit testing of extraction, filtering, call classification, and deduplication.
 */
data class RawNotificationSnapshot(
    val systemKey: String,
    val packageName: String,
    val appLabel: String,
    val category: String?,
    val templateClassName: String?,
    val channelId: String?,
    val flags: Int,
    val isOngoing: Boolean,
    val hasMediaSession: Boolean,
    val postTimeMs: Long,
    val title: String?,
    val text: String?,
    val subText: String?,
    val bigText: String?,
    val conversationTitle: String?,
    val isGroupConversation: Boolean,
    val latestMessageSender: String?,
    val latestMessageText: String?,
    val actionTitles: List<String>,
    val hasFullScreenIntent: Boolean,
    val isSimulated: Boolean = false
)

sealed class ExtractionOutcome {
    data class Accepted(val event: VisteonNotificationEvent) : ExtractionOutcome()
    data class Duplicate(val reason: String) : ExtractionOutcome()
    data class Filtered(val reason: String) : ExtractionOutcome()
}

/**
 * Stateful, bounded extractor performing supported-app resolution, structured
 * call vs message classification, promo/media/summary filtering, and duplicate suppression.
 */
class NotificationExtractor(
    private val maxDedupEntries: Int = MAX_DEDUP_ENTRIES,
    private val duplicateWindowMs: Long = DUPLICATE_WINDOW_MS
) {
    private val seenSignatures = LinkedHashMap<String, Long>(maxDedupEntries, 0.75f, true)
    private val preConnectSeenKeys = HashSet<String>()
    private val eventSeq = AtomicLong(1L)

    @Synchronized
    fun seedExistingKeys(keys: Collection<String>) {
        preConnectSeenKeys.clear()
        keys.take(128).forEach { preConnectSeenKeys.add(it) }
    }

    @Synchronized
    fun clearState() {
        seenSignatures.clear()
        preConnectSeenKeys.clear()
    }

    @Synchronized
    fun onNotificationRemovedKey(systemKey: String) {
        preConnectSeenKeys.remove(systemKey)
    }

    @Synchronized
    fun extract(
        raw: RawNotificationSnapshot,
        prefs: VisteonNotificationPreferences,
        defaultSmsPackage: String?,
        defaultDialerPackage: String?,
        nowMs: Long = System.currentTimeMillis()
    ): ExtractionOutcome {
        // 1. Do not replay pre-existing notifications when listener connects/reconnects unless updated later
        if (preConnectSeenKeys.remove(raw.systemKey)) {
            return ExtractionOutcome.Filtered("Pre-existing notification skipped on listener reconnect")
        }

        // 2. Reject group summaries, media playback notifications, and promotional/noise categories
        if ((raw.flags and FLAG_GROUP_SUMMARY) != 0) {
            return ExtractionOutcome.Filtered("Group summary notification filtered")
        }
        if (raw.hasMediaSession || isMediaNotification(raw)) {
            return ExtractionOutcome.Filtered("Media playback notification filtered")
        }
        if (isIgnoredSystemOrPromoCategory(raw.category)) {
            return ExtractionOutcome.Filtered("Non-alert category filtered: ${raw.category}")
        }

        // 3. Classify app & validate user opt-in preferences
        val category = resolveAppCategory(raw.packageName, defaultSmsPackage, defaultDialerPackage)
        if (category == SupportedAppCategory.UNKNOWN) {
            return ExtractionOutcome.Filtered("Unsupported app: ${raw.packageName}")
        }

        val isCall = isReliablyIncomingCall(raw, category)
        val isMissedCall = !isCall && category == SupportedAppCategory.PHONE_CALL && isMissedCallNotification(raw)
        if (!isCall && !isMissedCall && !isAppMessagesEnabled(category, prefs)) {
            return ExtractionOutcome.Filtered("App messages disabled by user preference: ${category.name}")
        }
        if (isCall && (category == SupportedAppCategory.WHATSAPP || category == SupportedAppCategory.INSTAGRAM) &&
            !prefs.internetCallsEnabled
        ) {
            return ExtractionOutcome.Filtered("Internet call alerts disabled by user preference")
        }
        if (category == SupportedAppCategory.PHONE_CALL && !isCall && !isMissedCall) {
            // Do not surface non-call carrier/voicemail/promo alerts from dialer unless structured call or missed call
            return ExtractionOutcome.Filtered("Dialer notification is not an active/incoming call")
        }

        // 4. Extract structured fields cleanly without fabricating missing details
        val sender = extractSender(raw, isCall || isMissedCall)
        val groupName = extractGroupName(raw, sender)
        val preview = if (isCall || isMissedCall) {
            extractCallPreview(raw, category)
        } else {
            extractMessagePreview(raw)
        }

        if (!isCall && !isMissedCall && sender.isNullOrBlank() && preview.isNullOrBlank()) {
            return ExtractionOutcome.Filtered("Empty notification content")
        }

        // Filter obvious WhatsApp/SMS checking/sync placeholders ("Checking for new messages", etc.)
        if (!isCall && !isMissedCall && raw.isOngoing && isBackgroundSyncPlaceholder(raw.title, raw.text)) {
            return ExtractionOutcome.Filtered("Background sync placeholder filtered")
        }

        val keyHash = shortHash(raw.systemKey)
        val eventType = when {
            isCall -> NotificationEventType.CALL_ALERT
            isMissedCall -> NotificationEventType.CALL_UPDATE
            else -> NotificationEventType.MESSAGE
        }
        val prio = if (isCall) NotificationPriority.HIGH_CALL else NotificationPriority.NORMAL_MESSAGE
        val callState = when {
            isCall -> resolveCallState(raw)
            isMissedCall -> "MISSED"
            else -> null
        }

        // 5. Deduplicate identical repeated posts within bounded window
        val sig = "$keyHash|${category.name}|${eventType.name}|${sender.orEmpty()}|${preview.orEmpty()}|${callState.orEmpty()}"
        val lastSeenAt = seenSignatures[sig]
        if (lastSeenAt != null && (nowMs - lastSeenAt) in 0L until duplicateWindowMs) {
            return ExtractionOutcome.Duplicate("Duplicate notification suppressed for ${category.name}")
        }
        seenSignatures[sig] = nowMs
        trimDedupCacheLocked()

        val ttlMs = if (isCall) {
            CALL_STALE_TIMEOUT_MS
        } else {
            prefs.normalized().popupDurationSec * 1000L
        }
        val eventId = "${shortHash("${raw.systemKey}|${raw.postTimeMs}")}-${eventSeq.getAndIncrement()}"
        val friendlyAppName = NotificationPresentationHelper.resolveFriendlyAppName(
            category = category,
            packageName = raw.packageName,
            resolvedPmLabel = raw.appLabel
        )
        val rawEvent = VisteonNotificationEvent(
            eventId = eventId,
            systemKeyHash = keyHash,
            packageName = raw.packageName,
            appName = friendlyAppName,
            appCategory = category,
            eventType = eventType,
            priority = prio,
            sender = sender,
            preview = preview,
            groupName = groupName,
            callState = callState,
            timestampMs = if (raw.postTimeMs > 0L) raw.postTimeMs else nowMs,
            expiresAtMs = nowMs + ttlMs,
            isSimulated = raw.isSimulated
        )
        return ExtractionOutcome.Accepted(NotificationPrivacyFilter.apply(rawEvent, prefs.privacyMode))
    }

    private fun resolveAppCategory(
        packageName: String,
        defaultSmsPackage: String?,
        defaultDialerPackage: String?
    ): SupportedAppCategory {
        val pkg = packageName.lowercase()
        return when {
            !defaultSmsPackage.isNullOrBlank() && pkg == defaultSmsPackage.lowercase() -> SupportedAppCategory.SMS
            pkg in FALLBACK_SMS_PACKAGES -> SupportedAppCategory.SMS
            pkg in WHATSAPP_PACKAGES -> SupportedAppCategory.WHATSAPP
            pkg == INSTAGRAM_PACKAGE -> SupportedAppCategory.INSTAGRAM
            !defaultDialerPackage.isNullOrBlank() && pkg == defaultDialerPackage.lowercase() -> SupportedAppCategory.PHONE_CALL
            pkg in KNOWN_DIALER_PACKAGES -> SupportedAppCategory.PHONE_CALL
            else -> SupportedAppCategory.UNKNOWN
        }
    }

    private fun isAppMessagesEnabled(category: SupportedAppCategory, prefs: VisteonNotificationPreferences): Boolean {
        return when (category) {
            SupportedAppCategory.SMS -> prefs.smsEnabled
            SupportedAppCategory.WHATSAPP -> prefs.whatsappEnabled
            SupportedAppCategory.INSTAGRAM -> prefs.instagramEnabled
            SupportedAppCategory.PHONE_CALL -> true
            SupportedAppCategory.UNKNOWN -> false
        }
    }

    private fun isMediaNotification(raw: RawNotificationSnapshot): Boolean {
        val cat = raw.category?.lowercase()
        val tpl = raw.templateClassName?.lowercase() ?: ""
        return cat == "transport" || tpl.contains("mediastyle")
    }

    private fun isIgnoredSystemOrPromoCategory(category: String?): Boolean {
        val cat = category?.lowercase() ?: return false
        return cat in IGNORED_CATEGORIES
    }

    /**
     * Classifies as incoming/active call ONLY using structured Android metadata
     * (CATEGORY_CALL, CallStyle template, or explicit ongoing call notification channel/actions) —
     * NEVER by keyword-matching ambiguous chat text.
     */
    private fun isReliablyIncomingCall(
        raw: RawNotificationSnapshot,
        category: SupportedAppCategory
    ): Boolean {
        val cat = raw.category?.lowercase()
        val tpl = raw.templateClassName?.lowercase() ?: ""
        if (cat == "call" || tpl.contains("callstyle")) {
            return true
        }
        val chan = raw.channelId?.lowercase() ?: ""
        val hasAnswerOrDeclineAction = raw.actionTitles.any { title ->
            val lower = title.lowercase()
            lower == "answer" || lower == "accept" || lower == "decline" || lower == "reject"
        }
        val looksLikeOngoingCallChannel = raw.isOngoing && (chan.contains("call") || chan.contains("voip"))
        return when (category) {
            SupportedAppCategory.PHONE_CALL -> hasAnswerOrDeclineAction || (raw.isOngoing && raw.hasFullScreenIntent)
            SupportedAppCategory.WHATSAPP,
            SupportedAppCategory.INSTAGRAM -> hasAnswerOrDeclineAction && (raw.hasFullScreenIntent || looksLikeOngoingCallChannel)
            else -> false
        }
    }

    private fun isMissedCallNotification(raw: RawNotificationSnapshot): Boolean {
        if (raw.category?.lowercase() == "missed_call") return true
        if (raw.isOngoing) return false
        return listOfNotNull(raw.title, raw.text).any {
            it.contains("missed call", ignoreCase = true)
        }
    }

    private fun resolveCallState(raw: RawNotificationSnapshot): String {
        val lowerActions = raw.actionTitles.map { it.lowercase() }
        val hasAccept = lowerActions.any { it == "answer" || it == "accept" }
        val hasDecline = lowerActions.any { it == "decline" || it == "reject" }
        val hasHangup = lowerActions.any {
            it.contains("hang up") || it.contains("hangup") || it == "end call" || it == "disconnect"
        }
        return when {
            hasAccept || (hasDecline && raw.hasFullScreenIntent) -> "RINGING"
            hasHangup -> "ONGOING"
            raw.hasFullScreenIntent || raw.isOngoing -> "RINGING"
            else -> "RINGING"
        }
    }

    private fun extractSender(raw: RawNotificationSnapshot, isCall: Boolean): String? {
        if (!isCall && !raw.latestMessageSender.isNullOrBlank()) {
            return raw.latestMessageSender.trim()
        }
        if (raw.isGroupConversation && !raw.title.isNullOrBlank()) {
            // Android non-MessagingStyle group summary often puts "Sender" in title or "Group: Sender"
            val t = raw.title.trim()
            val conv = raw.conversationTitle?.trim()
            if (!conv.isNullOrBlank() && t == conv && !raw.text.isNullOrBlank() && raw.text.contains(": ")) {
                return raw.text.substringBefore(": ").trim().takeIf { it.isNotEmpty() }
            }
            return t
        }
        return raw.title?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractGroupName(raw: RawNotificationSnapshot, sender: String?): String? {
        val conv = raw.conversationTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (raw.isGroupConversation && conv != sender) conv else null
    }

    private fun extractMessagePreview(raw: RawNotificationSnapshot): String? {
        val candidate = raw.latestMessageText
            ?: raw.bigText
            ?: raw.text
            ?: raw.subText
        return candidate?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractCallPreview(raw: RawNotificationSnapshot, category: SupportedAppCategory): String? {
        val rawCandidate = raw.text?.trim()?.takeIf { it.isNotEmpty() }
        if (rawCandidate != null) return rawCandidate
        return when (category) {
            SupportedAppCategory.PHONE_CALL -> "Incoming cellular call"
            SupportedAppCategory.WHATSAPP -> "WhatsApp call"
            SupportedAppCategory.INSTAGRAM -> "Instagram call"
            else -> "Incoming call"
        }
    }

    private fun isBackgroundSyncPlaceholder(title: String?, text: String?): Boolean {
        val t = (title.orEmpty() + " " + text.orEmpty()).lowercase()
        return t.contains("checking for new messages") ||
            t.contains("whatsapp web is currently active") ||
            t.contains("backing up messages")
    }

    private fun trimDedupCacheLocked() {
        while (seenSignatures.size > maxDedupEntries) {
            val eldest = seenSignatures.entries.firstOrNull()?.key ?: break
            seenSignatures.remove(eldest)
        }
    }

    companion object {
        const val FLAG_GROUP_SUMMARY = 0x00000200 // Notification.FLAG_GROUP_SUMMARY
        const val MAX_DEDUP_ENTRIES = 64
        const val DUPLICATE_WINDOW_MS = 15_000L
        const val CALL_STALE_TIMEOUT_MS = 60_000L

        private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
        private const val INSTAGRAM_PACKAGE = "com.instagram.android"
        private val FALLBACK_SMS_PACKAGES = setOf(
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.messaging",
            "com.android.mms"
        )
        private val KNOWN_DIALER_PACKAGES = setOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.server.telecom",
            "com.android.incallui"
        )
        private val IGNORED_CATEGORIES = setOf(
            "promo",
            "recommendation",
            "progress",
            "service",
            "sys",
            "status",
            "alarm",
            "err",
            "navigation",
            "transport"
        )

        fun shortHash(input: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                sb.append(String.format("%02x", bytes[i]))
            }
            return sb.toString()
        }
    }
}
