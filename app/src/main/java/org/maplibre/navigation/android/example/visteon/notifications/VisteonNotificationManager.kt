package org.maplibre.navigation.android.example.visteon.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Centralized Android notification & incoming call observer for Visteon.
 * - Filters notifications by user preferences, category, and app identity.
 * - Applies privacy filtering BEFORE exposing state or sending over Bluetooth.
 * - Enforces call prioritization, automatic expiry, bounded 10-entry in-memory history,
 *   and non-destructive dashboard dismissal (never cancels original phone notifications).
 */
object VisteonNotificationManager : VisteonNotificationListenerService.NotificationEventObserver {

    const val MAX_HISTORY_ENTRIES = 10

    private val _state = MutableStateFlow(VisteonNotificationState())
    val state: StateFlow<VisteonNotificationState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val initialized = AtomicBoolean(false)
    private val simSeq = AtomicInteger(1)

    @Volatile
    private var appContext: Context? = null

    private var prefsStore: VisteonNotificationPreferencesStore? = null
    private val extractor = NotificationExtractor()
    private val activeSystemKeysById = HashMap<String, String>() // eventId -> systemKeyHash
    private val rawSystemHistoryBuffer = ArrayDeque<VisteonNotificationEvent>() // capped at MAX_HISTORY_ENTRIES

    private var messageExpiryJob: Job? = null
    private var callExpiryJob: Job? = null

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (prefsStore == null) {
            prefsStore = VisteonNotificationPreferencesStore(app)
        }

        if (initialized.compareAndSet(false, true)) {
            VisteonNotificationListenerService.registerObserver(this)
            val loadedPrefs = prefsStore?.load() ?: VisteonNotificationPreferences()
            _state.value = _state.value.copy(
                preferences = loadedPrefs,
                hasNotificationAccess = VisteonNotificationListenerService.hasNotificationAccess(app),
                isPhoneSilentOrDnd = readIsPhoneSilentOrDnd(app)
            )
            Timber.d("VisteonNotificationManager initialized")
        } else {
            onAccessOrEnvironmentChanged()
        }
    }

    fun onAccessOrEnvironmentChanged(existingActiveKeys: Collection<String>? = null) {
        val ctx = appContext ?: return
        val hasAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx)
        val silentOrDnd = readIsPhoneSilentOrDnd(ctx)

        if (!hasAccess) {
            clearAllActiveAndHistory(
                hasAccess = false,
                isSilentOrDnd = silentOrDnd,
                op = "SYNC_CLEAR"
            )
            return
        }

        if (existingActiveKeys != null) {
            // Do not replay old notifications as new alerts upon listener (re)connection
            extractor.seedExistingKeys(existingActiveKeys)
        }
        _state.value = _state.value.copy(
            hasNotificationAccess = true,
            isPhoneSilentOrDnd = silentOrDnd,
            timestampMs = System.currentTimeMillis()
        )
    }

    override fun onListenerConnected(existingActiveKeys: Collection<String>) {
        onAccessOrEnvironmentChanged(existingActiveKeys)
    }

    override fun onListenerDisconnected() {
        onAccessOrEnvironmentChanged()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val ctx = appContext ?: return
        val currentPrefs = _state.value.preferences
        val raw = adaptStatusBarNotification(ctx, sbn)
        val outcome = synchronized(this) {
            extractor.extract(
                raw = raw,
                prefs = currentPrefs,
                defaultSmsPackage = resolveDefaultSmsPackage(ctx),
                defaultDialerPackage = resolveDefaultDialerPackage(ctx),
                nowMs = System.currentTimeMillis()
            )
        }
        applyExtractionOutcome(outcome, readIsPhoneSilentOrDnd(ctx))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val ctx = appContext ?: return
        val keyHash = NotificationExtractor.shortHash(sbn.key)
        synchronized(this) {
            extractor.onNotificationRemovedKey(sbn.key)
            val prev = _state.value
            var updatedCall = prev.activeCall
            var updatedMsg = prev.activeMessage
            var removedEvent: VisteonNotificationEvent? = null

            if (updatedCall?.systemKeyHash == keyHash) {
                removedEvent = updatedCall.copy(
                    eventType = NotificationEventType.REMOVED,
                    callState = "ENDED",
                    timestampMs = System.currentTimeMillis()
                )
                updatedCall = null
                callExpiryJob?.cancel()
            } else if (updatedMsg?.systemKeyHash == keyHash) {
                removedEvent = updatedMsg.copy(
                    eventType = NotificationEventType.REMOVED,
                    timestampMs = System.currentTimeMillis()
                )
                updatedMsg = null
                messageExpiryJob?.cancel()
            }

            if (removedEvent == null) {
                _state.value = prev.copy(
                    hasNotificationAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx),
                    isPhoneSilentOrDnd = readIsPhoneSilentOrDnd(ctx)
                )
                return
            }

            activeSystemKeysById.remove(removedEvent.eventId)
            _state.value = prev.copy(
                hasNotificationAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx),
                activeCall = updatedCall,
                activeMessage = updatedMsg,
                isPhoneSilentOrDnd = readIsPhoneSilentOrDnd(ctx),
                lastSystemEventOp = "REMOVE",
                lastChangedEvent = removedEvent,
                counters = prev.counters.copy(removedBySystem = prev.counters.removedBySystem + 1L),
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    fun updatePreferences(transform: (VisteonNotificationPreferences) -> VisteonNotificationPreferences) {
        val nextPrefs = transform(_state.value.preferences).normalized()
        prefsStore?.save(nextPrefs)

        synchronized(this) {
            val prev = _state.value
            if (!nextPrefs.historyEnabled) {
                rawSystemHistoryBuffer.clear()
            }
            val reFilteredCall = prev.activeCall?.let { NotificationPrivacyFilter.apply(it, nextPrefs.privacyMode) }
            val reFilteredMsg = prev.activeMessage?.let { NotificationPrivacyFilter.apply(it, nextPrefs.privacyMode) }
            val reFilteredHistory = if (nextPrefs.historyEnabled) {
                rawSystemHistoryBuffer.map { NotificationPrivacyFilter.apply(it, nextPrefs.privacyMode) }
            } else {
                emptyList()
            }
            val syncEvent = reFilteredCall ?: reFilteredMsg

            _state.value = prev.copy(
                preferences = nextPrefs,
                activeCall = reFilteredCall,
                activeMessage = reFilteredMsg,
                history = reFilteredHistory,
                lastSystemEventOp = if (syncEvent != null) "UPDATE" else prev.lastSystemEventOp,
                lastChangedEvent = syncEvent ?: prev.lastChangedEvent,
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    fun clearHistory() {
        synchronized(this) {
            rawSystemHistoryBuffer.clear()
            val prev = _state.value
            _state.value = prev.copy(
                history = emptyList(),
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    /**
     * Dismisses active popup locally in Visteon state/UI & synced dashboard WITHOUT dismissing
     * or altering the original Android system notification tray entry.
     */
    fun dismissCurrentFromDashboard() {
        synchronized(this) {
            val prev = _state.value
            val target = prev.primaryActiveAlert() ?: return
            val dismissedCall = if (target.eventType == NotificationEventType.CALL_ALERT) null else prev.activeCall
            val dismissedMsg = if (target.eventType != NotificationEventType.CALL_ALERT) null else prev.activeMessage
            if (dismissedCall == null) callExpiryJob?.cancel()
            if (dismissedMsg == null) messageExpiryJob?.cancel()

            val removedNotice = target.copy(
                eventType = NotificationEventType.REMOVED,
                timestampMs = System.currentTimeMillis()
            )
            _state.value = prev.copy(
                activeCall = dismissedCall,
                activeMessage = dismissedMsg,
                lastSystemEventOp = "REMOVE",
                lastChangedEvent = removedNotice,
                counters = prev.counters.copy(dismissedLocally = prev.counters.dismissedLocally + 1L),
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    // ---- Debug-only simulated events (never trigger real Android calls/SMS/tray entries) ----

    fun simulateIncomingMessage(category: SupportedAppCategory) {
        val ctx = appContext
        val prefs = _state.value.preferences
        val now = System.currentTimeMillis()
        val idx = simSeq.getAndIncrement()
        val (pkg, appName, sender, group, text) = when (category) {
            SupportedAppCategory.SMS -> listOf("com.android.mms", "Messages", "+1-555-0142", "", "Reached home safely? [SIM #$idx]")
            SupportedAppCategory.WHATSAPP -> listOf("com.whatsapp", "WhatsApp", "Asha", "Weekend Drive", "Meet at Starbucks exit in 10m [SIM #$idx]")
            SupportedAppCategory.INSTAGRAM -> listOf("com.instagram.android", "Instagram", "@arjun_drives", "", "Sent a reel about Nilgiris route [SIM #$idx]")
            else -> return
        }
        val raw = RawNotificationSnapshot(
            systemKey = "sim|$category|$idx",
            packageName = pkg,
            appLabel = appName,
            category = "msg",
            templateClassName = null,
            channelId = "sim_msg",
            flags = 0,
            isOngoing = false,
            hasMediaSession = false,
            postTimeMs = now,
            title = sender,
            text = text,
            subText = null,
            bigText = null,
            conversationTitle = group.takeIf { it.isNotEmpty() },
            isGroupConversation = group.isNotEmpty(),
            latestMessageSender = sender,
            latestMessageText = text,
            actionTitles = listOf("Reply", "Mark as read"),
            hasFullScreenIntent = false,
            isSimulated = true
        )
        val outcome = synchronized(this) {
            extractor.extract(raw, prefs, "com.android.mms", "com.android.dialer", now)
        }
        applyExtractionOutcome(outcome, ctx?.let { readIsPhoneSilentOrDnd(it) } ?: false)
    }

    fun simulateIncomingCall(category: SupportedAppCategory = SupportedAppCategory.PHONE_CALL) {
        val ctx = appContext
        val prefs = _state.value.preferences
        val now = System.currentTimeMillis()
        val idx = simSeq.getAndIncrement()
        val (pkg, appName, caller, subtitle) = when (category) {
            SupportedAppCategory.WHATSAPP -> listOf("com.whatsapp", "WhatsApp", "Rohan", "Incoming WhatsApp voice call [SIM #$idx]")
            SupportedAppCategory.INSTAGRAM -> listOf("com.instagram.android", "Instagram", "@maya", "Incoming Instagram video call [SIM #$idx]")
            else -> listOf("com.android.dialer", "Phone", "Mom (+91-98xxx-01)", "Incoming mobile call [SIM #$idx]")
        }
        val raw = RawNotificationSnapshot(
            systemKey = "sim|call|$idx",
            packageName = pkg,
            appLabel = appName,
            category = "call",
            templateClassName = "android.app.Notification\$CallStyle",
            channelId = "sim_call",
            flags = Notification.FLAG_ONGOING_EVENT,
            isOngoing = true,
            hasMediaSession = false,
            postTimeMs = now,
            title = caller,
            text = subtitle,
            subText = null,
            bigText = null,
            conversationTitle = null,
            isGroupConversation = false,
            latestMessageSender = null,
            latestMessageText = null,
            actionTitles = listOf("Answer", "Decline"),
            hasFullScreenIntent = true,
            isSimulated = true
        )
        val outcome = synchronized(this) {
            extractor.extract(raw, prefs, "com.android.mms", "com.android.dialer", now)
        }
        applyExtractionOutcome(outcome, ctx?.let { readIsPhoneSilentOrDnd(it) } ?: false)
    }

    fun simulateCallEnd() {
        synchronized(this) {
            val prev = _state.value
            val call = prev.activeCall ?: return
            callExpiryJob?.cancel()
            val ended = call.copy(
                eventType = NotificationEventType.REMOVED,
                callState = "ENDED",
                timestampMs = System.currentTimeMillis()
            )
            _state.value = prev.copy(
                activeCall = null,
                lastSystemEventOp = "REMOVE",
                lastChangedEvent = ended,
                counters = prev.counters.copy(removedBySystem = prev.counters.removedBySystem + 1L),
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    private fun applyExtractionOutcome(outcome: ExtractionOutcome, isSilentOrDnd: Boolean) {
        synchronized(this) {
            val prev = _state.value
            val baseCounters = prev.counters.copy(postedReceived = prev.counters.postedReceived + 1L)
            when (outcome) {
                is ExtractionOutcome.Filtered -> {
                    _state.value = prev.copy(
                        isPhoneSilentOrDnd = isSilentOrDnd,
                        counters = baseCounters.copy(filteredOut = baseCounters.filteredOut + 1L)
                    )
                }
                is ExtractionOutcome.Duplicate -> {
                    _state.value = prev.copy(
                        isPhoneSilentOrDnd = isSilentOrDnd,
                        counters = baseCounters.copy(duplicatesSuppressed = baseCounters.duplicatesSuppressed + 1L)
                    )
                }
                is ExtractionOutcome.Accepted -> {
                    val evt = outcome.event
                    val prefs = prev.preferences
                    val isUpdate = (evt.eventType == NotificationEventType.CALL_ALERT && prev.activeCall?.systemKeyHash == evt.systemKeyHash) ||
                        (evt.eventType == NotificationEventType.MESSAGE && prev.activeMessage?.systemKeyHash == evt.systemKeyHash)
                    val op = if (isUpdate) "UPDATE" else "POST"

                    var nextCall = prev.activeCall
                    var nextMsg = prev.activeMessage
                    if (evt.eventType == NotificationEventType.CALL_ALERT) {
                        nextCall = evt
                        scheduleCallExpiry(evt)
                    } else {
                        nextMsg = evt
                        scheduleMessageExpiry(evt)
                    }

                    if (prefs.historyEnabled) {
                        rawSystemHistoryBuffer.addFirst(evt)
                        while (rawSystemHistoryBuffer.size > MAX_HISTORY_ENTRIES) {
                            rawSystemHistoryBuffer.removeLast()
                        }
                    }
                    activeSystemKeysById[evt.eventId] = evt.systemKeyHash

                    val historySnapshot = if (prefs.historyEnabled) {
                        rawSystemHistoryBuffer.map { NotificationPrivacyFilter.apply(it, prefs.privacyMode) }
                    } else {
                        emptyList()
                    }

                    // Do NOT log raw sender or message preview text in unrestricted logs
                    Timber.d(
                        "VisteonNotification %s cat=%s type=%s id=%s prio=%s sim=%s",
                        op, evt.appCategory.name, evt.eventType.name, evt.eventId, evt.priority.name, evt.isSimulated
                    )

                    _state.value = prev.copy(
                        activeCall = nextCall,
                        activeMessage = nextMsg,
                        history = historySnapshot,
                        isPhoneSilentOrDnd = isSilentOrDnd,
                        lastSystemEventOp = op,
                        lastChangedEvent = evt,
                        counters = baseCounters.copy(acceptedEvents = baseCounters.acceptedEvents + 1L),
                        timestampMs = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    private fun scheduleMessageExpiry(event: VisteonNotificationEvent) {
        messageExpiryJob?.cancel()
        val expAt = event.expiresAtMs ?: return
        val delayMs = (expAt - System.currentTimeMillis()).coerceAtLeast(250L)
        messageExpiryJob = scope.launch {
            delay(delayMs)
            synchronized(this@VisteonNotificationManager) {
                val cur = _state.value
                if (cur.activeMessage?.eventId == event.eventId) {
                    val expiredEvent = cur.activeMessage.copy(
                        eventType = NotificationEventType.REMOVED,
                        timestampMs = System.currentTimeMillis()
                    )
                    _state.value = cur.copy(
                        activeMessage = null,
                        lastSystemEventOp = "EXPIRE",
                        lastChangedEvent = expiredEvent,
                        counters = cur.counters.copy(expiredEvents = cur.counters.expiredEvents + 1L),
                        timestampMs = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    private fun scheduleCallExpiry(event: VisteonNotificationEvent) {
        callExpiryJob?.cancel()
        val expAt = event.expiresAtMs ?: return
        val delayMs = (expAt - System.currentTimeMillis()).coerceAtLeast(1000L)
        callExpiryJob = scope.launch {
            delay(delayMs)
            synchronized(this@VisteonNotificationManager) {
                val cur = _state.value
                if (cur.activeCall?.eventId == event.eventId) {
                    val expiredEvent = cur.activeCall.copy(
                        eventType = NotificationEventType.REMOVED,
                        callState = "ENDED",
                        timestampMs = System.currentTimeMillis()
                    )
                    _state.value = cur.copy(
                        activeCall = null,
                        lastSystemEventOp = "EXPIRE",
                        lastChangedEvent = expiredEvent,
                        counters = cur.counters.copy(expiredEvents = cur.counters.expiredEvents + 1L),
                        timestampMs = System.currentTimeMillis()
                    )
                }
            }
        }
    }

    private fun clearAllActiveAndHistory(hasAccess: Boolean, isSilentOrDnd: Boolean, op: String) {
        synchronized(this) {
            messageExpiryJob?.cancel()
            callExpiryJob?.cancel()
            extractor.clearState()
            activeSystemKeysById.clear()
            rawSystemHistoryBuffer.clear()
            val prev = _state.value
            _state.value = prev.copy(
                hasNotificationAccess = hasAccess,
                activeCall = null,
                activeMessage = null,
                history = emptyList(),
                isPhoneSilentOrDnd = isSilentOrDnd,
                lastSystemEventOp = op,
                lastChangedEvent = null,
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    private fun adaptStatusBarNotification(ctx: Context, sbn: StatusBarNotification): RawNotificationSnapshot {
        val n = sbn.notification
        val extras = n.extras ?: Bundle.EMPTY
        val title = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
        val template = extras.getString(Notification.EXTRA_TEMPLATE)
        val hasMediaToken = extras.containsKey(Notification.EXTRA_MEDIA_SESSION)

        var latestSender: String? = null
        var latestMsgText: String? = null
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (messages != null && messages.isNotEmpty()) {
            val last = messages.lastOrNull() as? Bundle
            if (last != null) {
                latestMsgText = last.getCharSequence("text")?.toString()
                latestSender = last.getCharSequence("sender")?.toString()
                if (latestSender.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val person = last.getParcelable<Parcelable>("sender_person") as? android.app.Person
                    latestSender = person?.name?.toString()
                }
            }
        }

        val actionTitles = n.actions?.mapNotNull { it.title?.toString() } ?: emptyList()
        val chanId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) n.channelId else null

        return RawNotificationSnapshot(
            systemKey = sbn.key,
            packageName = sbn.packageName,
            appLabel = resolveAppLabel(ctx, sbn.packageName),
            category = n.category,
            templateClassName = template,
            channelId = chanId,
            flags = n.flags,
            isOngoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0,
            hasMediaSession = hasMediaToken,
            postTimeMs = sbn.postTime,
            title = title,
            text = text,
            subText = subText,
            bigText = bigText,
            conversationTitle = convTitle,
            isGroupConversation = isGroup,
            latestMessageSender = latestSender,
            latestMessageText = latestMsgText,
            actionTitles = actionTitles,
            hasFullScreenIntent = n.fullScreenIntent != null,
            isSimulated = false
        )
    }

    private fun resolveAppLabel(ctx: Context, packageName: String): String {
        return try {
            val pm = ctx.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        } catch (_: Exception) {
            packageName
        }
    }

    private fun resolveDefaultSmsPackage(ctx: Context): String? {
        return runCatching { Telephony.Sms.getDefaultSmsPackage(ctx) }.getOrNull()
    }

    private fun resolveDefaultDialerPackage(ctx: Context): String? {
        return runCatching {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            tm?.defaultDialerPackage
        }.getOrNull()
    }

    private fun readIsPhoneSilentOrDnd(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMuted = am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val dndActive = nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        return ringerMuted || dndActive
    }
}
