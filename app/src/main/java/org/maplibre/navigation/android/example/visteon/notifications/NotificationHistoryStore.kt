package org.maplibre.navigation.android.example.visteon.notifications

/**
 * Pure Kotlin state reducer for notification banners and bounded history.
 *
 * Ensures call lifecycle transitions (`RINGING` -> `ONGOING` -> `ENDED` / `MISSED`) update
 * existing call history entries in place while preserving original arrival timestamps, preventing
 * duplicate history records for the same call, and keeping separate calls distinct.
 */
internal class NotificationHistoryStore(
    private val maxHistoryEntries: Int = MAX_HISTORY_ENTRIES
) {
    private val rawHistory = ArrayDeque<VisteonNotificationEvent>()

    companion object {
        const val MAX_HISTORY_ENTRIES = 10
        private const val MISSED_CALL_CORRELATION_WINDOW_MS = 120_000L
        private val TERMINAL_CALL_STATES = setOf("ENDED", "MISSED", "DECLINED", "CANCELLED")
    }

    fun applyAcceptedEvent(
        prevState: VisteonNotificationState,
        evt: VisteonNotificationEvent
    ): VisteonNotificationState {
        val prefs = prevState.preferences
        var nextCall = prevState.activeCall
        var nextMsg = prevState.activeMessage
        var publishedEvent = evt

        when (evt.eventType) {
            NotificationEventType.CALL_ALERT -> {
                val existingCall = nextCall
                val isSameActiveCall = existingCall != null && existingCall.systemKeyHash == evt.systemKeyHash
                if (isSameActiveCall && existingCall != null) {
                    val preservedEvt = evt.copy(
                        eventId = existingCall.eventId,
                        timestampMs = existingCall.timestampMs
                    )
                    nextCall = preservedEvt
                    publishedEvent = preservedEvt
                    if (prefs.historyEnabled) {
                        upsertInHistory(preservedEvt)
                    }
                } else {
                    nextCall = evt
                    if (prefs.historyEnabled) {
                        addToHistoryFront(evt)
                    }
                }
            }

            NotificationEventType.CALL_UPDATE -> {
                // Missed-call or terminal call update posted by Dialer.
                val matchingActive = nextCall?.takeIf {
                    it.systemKeyHash == evt.systemKeyHash ||
                        sameSender(it.sender, evt.sender)
                }
                if (matchingActive != null) {
                    val updated = matchingActive.copy(
                        eventType = NotificationEventType.CALL_UPDATE,
                        callState = evt.callState ?: "ENDED",
                        sender = evt.sender ?: matchingActive.sender,
                        preview = evt.preview ?: matchingActive.preview
                    )
                    nextCall = null
                    publishedEvent = updated
                    if (prefs.historyEnabled) {
                        upsertInHistory(updated)
                    }
                } else {
                    val recentEndedIdx = findRecentCallIndexToUpdate(evt)
                    if (prefs.historyEnabled && recentEndedIdx >= 0) {
                        val existing = rawHistory[recentEndedIdx]
                        val updated = existing.copy(
                            eventType = NotificationEventType.CALL_UPDATE,
                            callState = evt.callState ?: existing.callState,
                            sender = evt.sender ?: existing.sender,
                            preview = evt.preview ?: existing.preview
                        )
                        rawHistory[recentEndedIdx] = updated
                        publishedEvent = updated
                    } else if (prefs.historyEnabled) {
                        addToHistoryFront(evt)
                    }
                }
            }

            NotificationEventType.MESSAGE -> {
                val existingMsg = nextMsg
                val isSameActiveMsg = existingMsg != null && existingMsg.systemKeyHash == evt.systemKeyHash
                if (isSameActiveMsg && existingMsg != null) {
                    val preservedEvt = evt.copy(
                        eventId = existingMsg.eventId,
                        timestampMs = existingMsg.timestampMs
                    )
                    nextMsg = preservedEvt
                    publishedEvent = preservedEvt
                    if (prefs.historyEnabled) {
                        upsertInHistory(preservedEvt)
                    }
                } else {
                    nextMsg = evt
                    if (prefs.historyEnabled) {
                        addToHistoryFront(evt)
                    }
                }
            }

            NotificationEventType.REMOVED -> {
                if (nextCall?.systemKeyHash == evt.systemKeyHash) {
                    nextCall = null
                }
                if (nextMsg?.systemKeyHash == evt.systemKeyHash) {
                    nextMsg = null
                }
            }

            NotificationEventType.SYNC_CLEAR -> {
                rawHistory.clear()
                nextCall = null
                nextMsg = null
            }
        }

        val filteredEvent = NotificationPrivacyFilter.apply(publishedEvent, prefs.privacyMode)
        val filteredHistory = if (prefs.historyEnabled) {
            rawHistory.map { NotificationPrivacyFilter.apply(it, prefs.privacyMode) }
        } else {
            emptyList()
        }

        return prevState.copy(
            activeCall = nextCall?.let { NotificationPrivacyFilter.apply(it, prefs.privacyMode) },
            activeMessage = nextMsg?.let { NotificationPrivacyFilter.apply(it, prefs.privacyMode) },
            history = filteredHistory,
            lastChangedEvent = filteredEvent
        )
    }

    fun handleNotificationRemoved(
        prevState: VisteonNotificationState,
        keyHash: String,
        terminalCallState: String = "ENDED"
    ): RemoveOutcome {
        val prefs = prevState.preferences
        var nextCall = prevState.activeCall
        var nextMsg = prevState.activeMessage
        var removedEvent: VisteonNotificationEvent? = null
        var callEnded = false

        val matchingOpenCall = nextCall?.takeIf { it.systemKeyHash == keyHash }
            ?: rawHistory.firstOrNull { it.systemKeyHash == keyHash && isOpenCallEntry(it) }

        if (matchingOpenCall != null) {
            val closedEntry = matchingOpenCall.copy(
                eventType = NotificationEventType.CALL_UPDATE,
                callState = terminalCallState
            )
            if (nextCall?.systemKeyHash == keyHash) {
                nextCall = null
            }
            if (prefs.historyEnabled) {
                upsertInHistory(closedEntry)
            }
            removedEvent = closedEntry.copy(eventType = NotificationEventType.REMOVED)
            callEnded = true
        }

        if (nextMsg?.systemKeyHash == keyHash) {
            if (removedEvent == null) {
                removedEvent = nextMsg.copy(
                    eventType = NotificationEventType.REMOVED
                )
            }
            nextMsg = null
        }

        if (removedEvent == null) {
            return RemoveOutcome(prevState, removedEvent = null, callEnded = false)
        }

        val filteredRemoved = NotificationPrivacyFilter.apply(removedEvent, prefs.privacyMode)
        val filteredHistory = if (prefs.historyEnabled) {
            rawHistory.map { NotificationPrivacyFilter.apply(it, prefs.privacyMode) }
        } else {
            emptyList()
        }

        return RemoveOutcome(
            state = prevState.copy(
                activeCall = nextCall?.let { NotificationPrivacyFilter.apply(it, prefs.privacyMode) },
                activeMessage = nextMsg?.let { NotificationPrivacyFilter.apply(it, prefs.privacyMode) },
                history = filteredHistory,
                lastChangedEvent = filteredRemoved
            ),
            removedEvent = filteredRemoved,
            callEnded = callEnded
        )
    }

    fun endActiveCall(
        prevState: VisteonNotificationState,
        terminalCallState: String = "ENDED"
    ): VisteonNotificationState? {
        val prefs = prevState.preferences
        val call = prevState.activeCall ?: return null
        val closedEntry = call.copy(
            eventType = NotificationEventType.CALL_UPDATE,
            callState = terminalCallState
        )
        if (prefs.historyEnabled) {
            upsertInHistory(closedEntry)
        }
        val filteredEnded = NotificationPrivacyFilter.apply(
            closedEntry.copy(eventType = NotificationEventType.REMOVED),
            prefs.privacyMode
        )
        val filteredHistory = if (prefs.historyEnabled) {
            rawHistory.map { NotificationPrivacyFilter.apply(it, prefs.privacyMode) }
        } else {
            emptyList()
        }
        return prevState.copy(
            activeCall = null,
            history = filteredHistory,
            lastChangedEvent = filteredEnded
        )
    }

    fun expireActiveCallIfMatching(
        prevState: VisteonNotificationState,
        eventId: String
    ): VisteonNotificationState? {
        val call = prevState.activeCall ?: return null
        if (call.eventId != eventId) return null
        return endActiveCall(prevState, terminalCallState = "ENDED")
    }

    fun expireActiveMessageIfMatching(
        prevState: VisteonNotificationState,
        eventId: String
    ): VisteonNotificationState? {
        val msg = prevState.activeMessage ?: return null
        if (msg.eventId != eventId) return null
        return prevState.copy(activeMessage = null)
    }

    fun recomputeFilteredHistory(privacyMode: NotificationPrivacyMode, historyEnabled: Boolean): List<VisteonNotificationEvent> {
        if (!historyEnabled) {
            rawHistory.clear()
            return emptyList()
        }
        return rawHistory.map { NotificationPrivacyFilter.apply(it, privacyMode) }
    }

    fun clearHistory() {
        rawHistory.clear()
    }

    private fun addToHistoryFront(evt: VisteonNotificationEvent) {
        rawHistory.removeAll { it.eventId == evt.eventId }
        rawHistory.addFirst(evt)
        while (rawHistory.size > maxHistoryEntries) {
            rawHistory.removeLast()
        }
    }

    private fun upsertInHistory(evt: VisteonNotificationEvent) {
        val byId = rawHistory.indexOfFirst { it.eventId == evt.eventId }
        if (byId >= 0) {
            rawHistory[byId] = evt
            return
        }
        val byOpenHash = rawHistory.indexOfFirst {
            it.systemKeyHash == evt.systemKeyHash && isOpenCallEntry(it)
        }
        if (byOpenHash >= 0) {
            rawHistory[byOpenHash] = evt.copy(timestampMs = rawHistory[byOpenHash].timestampMs)
            return
        }
        addToHistoryFront(evt)
    }

    private fun findRecentCallIndexToUpdate(missedEvt: VisteonNotificationEvent): Int {
        return rawHistory.indexOfFirst { entry ->
            entry.appCategory == SupportedAppCategory.PHONE_CALL &&
                (missedEvt.timestampMs - entry.timestampMs) <= MISSED_CALL_CORRELATION_WINDOW_MS &&
                sameSender(entry.sender, missedEvt.sender) &&
                entry.callState?.uppercase() != "MISSED" &&
                (entry.eventType == NotificationEventType.CALL_ALERT ||
                    entry.callState?.uppercase() == "ENDED" ||
                    isOpenCallEntry(entry))
        }
    }

    private fun isOpenCallEntry(entry: VisteonNotificationEvent): Boolean {
        val state = entry.callState?.uppercase() ?: return false
        return entry.eventType == NotificationEventType.CALL_ALERT && state !in TERMINAL_CALL_STATES
    }

    private fun sameSender(a: String?, b: String?): Boolean {
        val left = a?.trim()?.lowercase().orEmpty()
        val right = b?.trim()?.lowercase().orEmpty()
        if (left.isEmpty() || right.isEmpty()) return false
        if (left == right) return true
        val digitsA = left.filter { it.isDigit() }
        val digitsB = right.filter { it.isDigit() }
        return digitsA.length >= 7 && digitsB.length >= 7 && digitsA.takeLast(7) == digitsB.takeLast(7)
    }

    data class RemoveOutcome(
        val state: VisteonNotificationState,
        val removedEvent: VisteonNotificationEvent?,
        val callEnded: Boolean
    )
}
