package org.maplibre.navigation.android.example.visteon.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationEventEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationStateEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.ui.NotificationListFilter
import org.maplibre.navigation.android.example.visteon.ui.VisteonNotificationsFragment
import java.util.TimeZone

class VisteonNotificationRegressionTest {

    private fun rawSnapshot(
        key: String,
        pkg: String,
        appLabel: String = "",
        category: String? = "msg",
        template: String? = null,
        channelId: String? = "messages",
        isOngoing: Boolean = false,
        postTimeMs: Long,
        title: String?,
        text: String?,
        convTitle: String? = null,
        isGroup: Boolean = false,
        latestSender: String? = title,
        latestText: String? = text,
        actions: List<String> = emptyList(),
        hasFullScreen: Boolean = false
    ) = RawNotificationSnapshot(
        systemKey = key,
        packageName = pkg,
        appLabel = appLabel,
        category = category,
        templateClassName = template,
        channelId = channelId,
        flags = 0,
        isOngoing = isOngoing,
        hasMediaSession = false,
        postTimeMs = postTimeMs,
        title = title,
        text = text,
        subText = null,
        bigText = null,
        conversationTitle = convTitle,
        isGroupConversation = isGroup,
        latestMessageSender = latestSender,
        latestMessageText = latestText,
        actionTitles = actions,
        hasFullScreenIntent = hasFullScreen
    )

    @Test
    fun `sms and social messages arriving during ringing call are ingested recorded once and surfaced if unexpired when call ends`() {
        val extractor = NotificationExtractor()
        val store = NotificationHistoryStore(maxHistoryEntries = 10)
        val prefs = VisteonNotificationPreferences(popupDurationSec = 10)
        var state = VisteonNotificationState(hasNotificationAccess = true, preferences = prefs)

        val t0 = System.currentTimeMillis()

        // 1. Incoming cellular call starts ringing
        val call = (extractor.extract(
            rawSnapshot(
                key = "0|com.android.dialer|1|null|100",
                pkg = "com.android.dialer",
                category = "call",
                template = "android.app.Notification\$CallStyle",
                isOngoing = true,
                postTimeMs = t0,
                title = "Mom",
                text = "Incoming call",
                latestSender = null,
                latestText = null,
                actions = listOf("Answer", "Decline"),
                hasFullScreen = true
            ),
            prefs,
            defaultSmsPackage = "com.android.messaging",
            defaultDialerPackage = "com.android.dialer",
            nowMs = t0
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, call)
        assertEquals(call.eventId, state.primaryActiveAlert(t0)?.eventId)

        // 2. Real SMS (com.android.messaging) arrives while call is ringing
        val tSms = t0 + 2_000L
        val sms = (extractor.extract(
            rawSnapshot(
                key = "0|com.android.messaging|10|null|100",
                pkg = "com.android.messaging",
                postTimeMs = tSms,
                title = "+15550100",
                text = "Gate code is 4821",
                actions = listOf("Reply", "Mark as read")
            ),
            prefs,
            defaultSmsPackage = "com.android.messaging",
            defaultDialerPackage = "com.android.dialer",
            nowMs = tSms
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, sms)

        // Duplicate immediate SMS repost suppressed
        val dupOutcome = extractor.extract(
            rawSnapshot(
                key = "0|com.android.messaging|10|null|100",
                pkg = "com.android.messaging",
                postTimeMs = tSms + 200L,
                title = "+15550100",
                text = "Gate code is 4821"
            ),
            prefs,
            defaultSmsPackage = "com.android.messaging",
            defaultDialerPackage = "com.android.dialer",
            nowMs = tSms + 200L
        )
        assertTrue(dupOutcome is ExtractionOutcome.Duplicate)

        // 3. WhatsApp message also arrives while call is still ringing
        val tWa = t0 + 5_000L
        val wa = (extractor.extract(
            rawSnapshot(
                key = "0|com.whatsapp|11|null|100",
                pkg = "com.whatsapp",
                postTimeMs = tWa,
                title = "Asha",
                text = "Meeting pushed 15 min",
                convTitle = "Team Drive",
                isGroup = true
            ),
            prefs,
            defaultSmsPackage = "com.android.messaging",
            defaultDialerPackage = "com.android.dialer",
            nowMs = tWa
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, wa)

        // Display priority keeps activeCall on top while ALL messages stay recorded in history once each
        assertEquals(NotificationEventType.CALL_ALERT, state.primaryActiveAlert(tWa)?.eventType)
        assertEquals("Phone", state.activeCall?.appName)
        assertEquals(3, state.history.size)
        assertEquals("WhatsApp", state.history[0].appName)
        assertEquals("Team Drive", state.history[0].groupName)
        assertEquals("Messages", state.history[1].appName)
        assertEquals("Gate code is 4821", state.history[1].preview)
        assertEquals(tSms, state.history[1].timestampMs)
        assertEquals("Phone", state.history[2].appName)

        // Dashboard BLE wire state preserves both activeCall and latest unexpired activeMessage simultaneously
        val encodedStateJson = BleProtocolCodec.encodeNotificationStateEnvelope(
            messageId = 9,
            state = state,
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES,
            nowMs = tWa
        ).decodeToString()
        val wireState = BleProtocolCodec.json.decodeFromString<BleNotificationStateEnvelope>(encodedStateJson)
        assertNotNull(wireState.payload.activeCall)
        assertNotNull(wireState.payload.activeMessage)
        assertEquals("WhatsApp", wireState.payload.activeMessage?.appName)

        // 4. Call ends at tWa + 2s while WhatsApp message (expiresAt tWa + 10s) is STILL unexpired
        val tCallEnd = tWa + 2_000L
        state = store.handleNotificationRemoved(state, call.systemKeyHash, terminalCallState = "ENDED").state
        assertNull(state.activeCall)
        // Call ends -> remaining unexpired activeMessage surfaces cleanly!
        assertEquals(wa.eventId, state.primaryActiveAlert(tCallEnd)?.eventId)
        // History retains call (Call ended, arrival t0) + SMS + WhatsApp untouched
        assertEquals(3, state.history.size)
        assertEquals("ENDED", state.history[2].callState)
        assertEquals(t0, state.history[2].timestampMs)

        // 5. After message TTL expires (tWa + 11s), it is NEVER replayed as active alert
        val expiredTime = tWa + 11_000L
        assertNull(state.primaryActiveAlert(expiredTime))
    }

    @Test
    fun `supported internet calls instagram messages toggles privacy durations and sound preferences behave consistently`() {
        val extractor = NotificationExtractor()
        val prefs = VisteonNotificationPreferences(
            smsEnabled = true,
            whatsappEnabled = false,
            instagramEnabled = true,
            internetCallsEnabled = true,
            popupDurationSec = 3,
            soundMode = NotificationSoundMode.SILENT_DASHBOARD,
            privacyMode = NotificationPrivacyMode.SENDER_ONLY
        )

        // WhatsApp message disabled when whatsappEnabled = false
        val waMsgDisabled = extractor.extract(
            rawSnapshot(
                key = "wa-m1",
                pkg = "com.whatsapp",
                postTimeMs = 10_000L,
                title = "Leo",
                text = "Hello"
            ),
            prefs, null, null, 10_000L
        )
        assertTrue(waMsgDisabled is ExtractionOutcome.Filtered)

        // WhatsApp incoming VoIP call allowed when internetCallsEnabled = true (even if messages off)
        val waCall = extractor.extract(
            rawSnapshot(
                key = "wa-c1",
                pkg = "com.whatsapp",
                category = "call",
                channelId = "voip_call",
                isOngoing = true,
                postTimeMs = 11_000L,
                title = "Leo",
                text = "WhatsApp voice call",
                actions = listOf("Answer", "Decline"),
                hasFullScreen = true
            ),
            prefs, null, null, 11_000L
        )
        assertTrue(waCall is ExtractionOutcome.Accepted)
        val waCallEvt = (waCall as ExtractionOutcome.Accepted).event
        assertEquals(NotificationEventType.CALL_ALERT, waCallEvt.eventType)
        assertEquals("WhatsApp", waCallEvt.appName)
        assertEquals("RINGING", waCallEvt.callState)
        assertNull(waCallEvt.preview) // SENDER_ONLY privacy applied!

        // Instagram video call suppressed when internetCallsEnabled = false
        val noVoipPrefs = prefs.copy(internetCallsEnabled = false)
        val igCallDenied = extractor.extract(
            rawSnapshot(
                key = "ig-c1",
                pkg = "com.instagram.android",
                category = "call",
                channelId = "ig_call",
                isOngoing = true,
                postTimeMs = 12_000L,
                title = "@maya",
                text = "Instagram video chat",
                actions = listOf("Answer", "Decline"),
                hasFullScreen = true
            ),
            noVoipPrefs, null, null, 12_000L
        )
        assertTrue(igCallDenied is ExtractionOutcome.Filtered)

        // Instagram DM allowed and respects 3s/5s/10s duration normalization
        assertEquals(3, VisteonNotificationPreferences(popupDurationSec = 3).normalized().popupDurationSec)
        assertEquals(5, VisteonNotificationPreferences(popupDurationSec = 5).normalized().popupDurationSec)
        assertEquals(10, VisteonNotificationPreferences(popupDurationSec = 10).normalized().popupDurationSec)
        assertEquals(5, VisteonNotificationPreferences(popupDurationSec = 99).normalized().popupDurationSec)

        val igDm = (extractor.extract(
            rawSnapshot(
                key = "ig-m1",
                pkg = "com.instagram.android",
                postTimeMs = 13_000L,
                title = "@arjun",
                text = "Check the route pin"
            ),
            prefs, null, null, 13_000L
        ) as ExtractionOutcome.Accepted).event
        assertEquals("Instagram", igDm.appName)
        assertEquals("@arjun", igDm.sender)
        assertNull(igDm.preview) // SENDER_ONLY
        assertEquals(16_000L, igDm.expiresAtMs) // 3s duration

        // Wire envelope carries soundMode and privacyMode cleanly
        val json = BleProtocolCodec.encodeNotificationEventEnvelope(
            1, igDm, "POST", prefs, VisteonBleConstants.MAX_MESSAGE_BYTES, nowMs = 13_500L
        ).decodeToString()
        val decoded = BleProtocolCodec.json.decodeFromString<BleNotificationEventEnvelope>(json)
        assertEquals("SILENT_DASHBOARD", decoded.payload.soundMode)
        assertEquals("Instagram", decoded.payload.appName)
        assertFalse(json.contains("Check the route pin"))
    }

    @Test
    fun `history filtering clear history reconnect no replay and fixed timestamp helpers work together`() {
        val extractor = NotificationExtractor()
        val store = NotificationHistoryStore(maxHistoryEntries = 10)
        val prefs = VisteonNotificationPreferences()
        var state = VisteonNotificationState(hasNotificationAccess = true, preferences = prefs)

        // Seed pre-existing keys on access grant -> no replay
        extractor.seedExistingKeys(listOf("old-sms-key"))
        assertTrue(
            extractor.extract(
                rawSnapshot(
                    key = "old-sms-key",
                    pkg = "com.google.android.apps.messaging",
                    postTimeMs = 1_000L,
                    title = "Old Sender",
                    text = "Stale message"
                ),
                prefs, null, null, 50_000L
            ) is ExtractionOutcome.Filtered
        )

        val nowMs = System.currentTimeMillis()
        val msg = (extractor.extract(
            rawSnapshot(
                key = "new-sms-key",
                pkg = "com.google.android.apps.messaging",
                postTimeMs = nowMs,
                title = "Bank Alert",
                text = "Statement ready"
            ),
            prefs, "com.google.android.apps.messaging", null, nowMs
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, msg)

        val call = (extractor.extract(
            rawSnapshot(
                key = "new-call-key",
                pkg = "com.android.dialer",
                category = "call",
                template = "android.app.Notification\$CallStyle",
                isOngoing = true,
                postTimeMs = nowMs + 1_000L,
                title = "Ravi",
                text = "Incoming call",
                latestSender = null,
                latestText = null,
                actions = listOf("Answer", "Decline"),
                hasFullScreen = true
            ),
            prefs, "com.google.android.apps.messaging", "com.android.dialer", nowMs + 1_000L
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, call)

        // Notifications tab filter checks: ALL suppresses activeCall banner duplicate, MESSAGES shows SMS, CALLS hides active call until ended
        val allVisible = VisteonNotificationsFragment.filterHistoryForDisplay(state, NotificationListFilter.ALL, nowMs + 2_000L)
        val msgsVisible = VisteonNotificationsFragment.filterHistoryForDisplay(state, NotificationListFilter.MESSAGES, nowMs + 2_000L)
        val callsWhileRinging = VisteonNotificationsFragment.filterHistoryForDisplay(state, NotificationListFilter.CALLS, nowMs + 2_000L)
        assertEquals(1, allVisible.size)
        assertEquals("Messages", allVisible.first().appName)
        assertEquals(1, msgsVisible.size)
        assertEquals(0, callsWhileRinging.size)

        // End call -> now Call ended entry is visible in CALLS filter with fixed HH:mm label
        state = store.endActiveCall(state, "ENDED")!!
        val callsAfterEnd = VisteonNotificationsFragment.filterHistoryForDisplay(state, NotificationListFilter.CALLS, nowMs + 5_000L)
        assertEquals(1, callsAfterEnd.size)
        assertEquals("Call ended", NotificationPresentationHelper.formatCallStatusLabel(callsAfterEnd.first().callState))
        val formattedTime = NotificationPresentationHelper.formatFixedTimestamp(callsAfterEnd.first().timestampMs, nowMs + 5_000L, TimeZone.getTimeZone("UTC"))
        assertTrue(Regex("^\\d{2}:\\d{2}$").matches(formattedTime))

        // Clear history empties buffer cleanly
        store.clearHistory()
        assertTrue(store.recomputeFilteredHistory(prefs.privacyMode, prefs.historyEnabled).isEmpty())
    }
}
