package org.maplibre.navigation.android.example.visteon.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ui.NotificationListFilter
import org.maplibre.navigation.android.example.visteon.ui.VisteonNotificationsFragment
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class VisteonNotificationLifecycleTest {

    private fun sampleSnapshot(
        key: String,
        pkg: String,
        appLabel: String = "",
        category: String? = "call",
        template: String? = "android.app.Notification\$CallStyle",
        isOngoing: Boolean = true,
        postTimeMs: Long = 1_000L,
        title: String? = "Dad",
        text: String? = "Incoming call",
        actions: List<String> = listOf("Answer", "Decline"),
        hasFullScreen: Boolean = true
    ) = RawNotificationSnapshot(
        systemKey = key,
        packageName = pkg,
        appLabel = appLabel,
        category = category,
        templateClassName = template,
        channelId = "calls",
        flags = 0,
        isOngoing = isOngoing,
        hasMediaSession = false,
        postTimeMs = postTimeMs,
        title = title,
        text = text,
        subText = null,
        bigText = null,
        conversationTitle = null,
        isGroupConversation = false,
        latestMessageSender = if (category == "msg") title else null,
        latestMessageText = if (category == "msg") text else null,
        actionTitles = actions,
        hasFullScreenIntent = hasFullScreen
    )

    @Test
    fun `friendly app name resolution strips raw package ids and maps readable labels`() {
        assertEquals(
            "Phone",
            NotificationPresentationHelper.resolveFriendlyAppName(
                SupportedAppCategory.PHONE_CALL,
                "com.android.dialer",
                "com.android.dialer"
            )
        )
        assertEquals(
            "Messages",
            NotificationPresentationHelper.resolveFriendlyAppName(
                SupportedAppCategory.SMS,
                "com.google.android.apps.messaging",
                ""
            )
        )
        assertEquals(
            "WhatsApp",
            NotificationPresentationHelper.resolveFriendlyAppName(
                SupportedAppCategory.WHATSAPP,
                "com.whatsapp",
                "com.whatsapp"
            )
        )
        assertEquals(
            "Instagram",
            NotificationPresentationHelper.resolveFriendlyAppName(
                SupportedAppCategory.INSTAGRAM,
                "com.instagram.android",
                null
            )
        )
        assertEquals(
            "Google Messages",
            NotificationPresentationHelper.resolveFriendlyAppName(
                SupportedAppCategory.SMS,
                "com.google.android.apps.messaging",
                "Google Messages"
            )
        )
    }

    @Test
    fun `extractor preserves raw packageName internally while exposing readable appName`() {
        val extractor = NotificationExtractor()
        val prefs = VisteonNotificationPreferences()

        val smsOutcome = extractor.extract(
            sampleSnapshot(
                key = "0|com.google.android.apps.messaging|1|null|100",
                pkg = "com.google.android.apps.messaging",
                appLabel = "com.google.android.apps.messaging",
                category = "msg",
                template = null,
                isOngoing = false,
                postTimeMs = 1_700_000_000_000L,
                title = "Sam",
                text = "On my way",
                actions = listOf("Reply"),
                hasFullScreen = false
            ),
            prefs,
            defaultSmsPackage = "com.google.android.apps.messaging",
            defaultDialerPackage = "com.google.android.dialer",
            nowMs = 1_700_000_000_000L
        )
        assertTrue(smsOutcome is ExtractionOutcome.Accepted)
        val smsEvent = (smsOutcome as ExtractionOutcome.Accepted).event
        assertEquals("com.google.android.apps.messaging", smsEvent.packageName)
        assertEquals("Messages", smsEvent.appName)

        val callOutcome = extractor.extract(
            sampleSnapshot(
                key = "0|com.google.android.dialer|2|null|100",
                pkg = "com.google.android.dialer",
                appLabel = "",
                postTimeMs = 1_700_000_010_000L
            ),
            prefs,
            defaultSmsPackage = "com.google.android.apps.messaging",
            defaultDialerPackage = "com.google.android.dialer",
            nowMs = 1_700_000_010_000L
        )
        assertTrue(callOutcome is ExtractionOutcome.Accepted)
        val callEvent = (callOutcome as ExtractionOutcome.Accepted).event
        assertEquals("com.google.android.dialer", callEvent.packageName)
        assertEquals("Phone", callEvent.appName)
        assertEquals("Ringing", NotificationPresentationHelper.formatCallStatusLabel(callEvent.callState))
    }

    @Test
    fun `fixed timestamp formats 24-hour HH mm for same day and compact date for previous day`() {
        val utc = TimeZone.getTimeZone("UTC")
        val nowCal = Calendar.getInstance(utc, Locale.US).apply {
            set(2026, Calendar.DECEMBER, 2, 18, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val sameDayCal = Calendar.getInstance(utc, Locale.US).apply {
            set(2026, Calendar.DECEMBER, 2, 9, 5, 12)
            set(Calendar.MILLISECOND, 0)
        }
        val prevDayCal = Calendar.getInstance(utc, Locale.US).apply {
            set(2026, Calendar.DECEMBER, 1, 22, 41, 0)
            set(Calendar.MILLISECOND, 0)
        }

        assertEquals(
            "09:05",
            NotificationPresentationHelper.formatFixedTimestamp(sameDayCal.timeInMillis, nowCal.timeInMillis, utc)
        )
        assertEquals(
            "01 Dec 22:41",
            NotificationPresentationHelper.formatFixedTimestamp(prevDayCal.timeInMillis, nowCal.timeInMillis, utc)
        )
    }

    @Test
    fun `call lifecycle updates history in place preserving timestamp avoids duplicates and renders cleanly`() {
        val extractor = NotificationExtractor()
        val store = NotificationHistoryStore(maxHistoryEntries = 10)
        val prefs = VisteonNotificationPreferences()
        var state = VisteonNotificationState(hasNotificationAccess = true, preferences = prefs)

        val arrivalMs = System.currentTimeMillis()
        // 1. Incoming call arrives -> activeCall set, history contains 1 ringing entry, list excludes active card
        val ringing = (extractor.extract(
            sampleSnapshot(
                key = "0|com.android.dialer|55|null|100",
                pkg = "com.android.dialer",
                postTimeMs = arrivalMs,
                title = "Maya",
                actions = listOf("Answer", "Decline")
            ),
            prefs,
            defaultSmsPackage = null,
            defaultDialerPackage = "com.android.dialer",
            nowMs = arrivalMs
        ) as ExtractionOutcome.Accepted).event

        state = store.applyAcceptedEvent(state, ringing)
        assertNotNull(state.activeCall)
        assertEquals(1, state.history.size)
        assertEquals("RINGING", state.history.first().callState)
        assertEquals(arrivalMs, state.history.first().timestampMs)
        assertTrue(
            VisteonNotificationsFragment.filterHistoryForDisplay(
                state,
                NotificationListFilter.ALL,
                nowMs = arrivalMs
            ).isEmpty()
        )

        // 2. Call answered -> updated notification with Hang up -> same single entry becomes ONGOING, arrivalMs preserved
        val updateMs = arrivalMs + 8_000L
        val ongoing = (extractor.extract(
            sampleSnapshot(
                key = "0|com.android.dialer|55|null|100",
                pkg = "com.android.dialer",
                postTimeMs = updateMs,
                title = "Maya",
                text = "Ongoing call",
                actions = listOf("Hang up")
            ),
            prefs,
            defaultSmsPackage = null,
            defaultDialerPackage = "com.android.dialer",
            nowMs = updateMs
        ) as ExtractionOutcome.Accepted).event

        state = store.applyAcceptedEvent(state, ongoing)
        assertNotNull(state.activeCall)
        assertEquals("ONGOING", state.activeCall?.callState)
        assertEquals("In call", NotificationPresentationHelper.formatCallStatusLabel(state.activeCall?.callState))
        assertEquals(1, state.history.size)
        assertEquals(arrivalMs, state.history.first().timestampMs)
        assertEquals("ONGOING", state.history.first().callState)

        // 3. Ordinary message arrives during active call -> call retains banner priority
        val msgMs = arrivalMs + 10_000L
        val msg = (extractor.extract(
            sampleSnapshot(
                key = "0|com.whatsapp|99|null|100",
                pkg = "com.whatsapp",
                category = "msg",
                template = null,
                isOngoing = false,
                postTimeMs = msgMs,
                title = "Asha",
                text = "Are you driving?",
                actions = listOf("Reply"),
                hasFullScreen = false
            ),
            prefs,
            defaultSmsPackage = null,
            defaultDialerPackage = "com.android.dialer",
            nowMs = msgMs
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, msg)
        assertEquals(NotificationEventType.CALL_ALERT, state.primaryActiveAlert(nowMs = msgMs)?.eventType)
        assertEquals(2, state.history.size)

        // 4. Call notification removed -> activeCall cleared promptly & history entry updates to ENDED with arrivalMs intact
        val removed = store.handleNotificationRemoved(state, ringing.systemKeyHash, terminalCallState = "ENDED")
        assertTrue(removed.callEnded)
        state = removed.state
        assertNull(state.activeCall)
        val endedInHistory = state.history.first { it.sender == "Maya" }
        assertEquals("ENDED", endedInHistory.callState)
        assertEquals("Call ended", NotificationPresentationHelper.formatCallStatusLabel(endedInHistory.callState))
        assertEquals(arrivalMs, endedInHistory.timestampMs)

        // Once ended, Maya's Call ended card appears in scrollable history
        val visibleHistory = VisteonNotificationsFragment.filterHistoryForDisplay(
            state,
            NotificationListFilter.CALLS,
            nowMs = msgMs
        )
        assertEquals(1, visibleHistory.size)
        assertEquals("ENDED", visibleHistory.first().callState)
    }

    @Test
    fun `missed call updates recent ended call and separate repeated calls remain distinct`() {
        val extractor = NotificationExtractor()
        val store = NotificationHistoryStore(maxHistoryEntries = 10)
        val prefs = VisteonNotificationPreferences()
        var state = VisteonNotificationState(hasNotificationAccess = true, preferences = prefs)

        // First call arrives then ends then Dialer posts Missed call
        val firstTs = 1_700_001_000_000L
        val call1 = (extractor.extract(
            sampleSnapshot(key = "0|com.android.dialer|10|null|100", pkg = "com.android.dialer", postTimeMs = firstTs, title = "+15550199"),
            prefs, null, "com.android.dialer", firstTs
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, call1)
        state = store.handleNotificationRemoved(state, call1.systemKeyHash).state
        assertEquals(1, state.history.size)
        assertEquals("ENDED", state.history.first().callState)

        val missed = (extractor.extract(
            sampleSnapshot(
                key = "0|com.android.dialer|20|null|100",
                pkg = "com.android.dialer",
                category = "missed_call",
                template = null,
                isOngoing = false,
                postTimeMs = firstTs + 20_000L,
                title = "Missed call",
                text = "+15550199",
                actions = emptyList(),
                hasFullScreen = false
            ).copy(title = "+15550199", text = "Missed call"),
            prefs, null, "com.android.dialer", firstTs + 20_000L
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, missed)
        assertEquals(1, state.history.size)
        assertEquals("MISSED", state.history.first().callState)
        assertEquals("Missed call", NotificationPresentationHelper.formatCallStatusLabel(state.history.first().callState))
        assertEquals(firstTs, state.history.first().timestampMs)

        // Second separate call from same caller arrives later -> kept as separate entry!
        val secondTs = firstTs + 300_000L
        val call2 = (extractor.extract(
            sampleSnapshot(key = "0|com.android.dialer|10|null|100", pkg = "com.android.dialer", postTimeMs = secondTs, title = "+15550199"),
            prefs, null, "com.android.dialer", secondTs
        ) as ExtractionOutcome.Accepted).event
        state = store.applyAcceptedEvent(state, call2)
        assertEquals(2, state.history.size)
        assertEquals(secondTs, state.history[0].timestampMs)
        assertEquals(firstTs, state.history[1].timestampMs)
        assertEquals("RINGING", state.history[0].callState)
        assertEquals("MISSED", state.history[1].callState)
    }

    @Test
    fun `history buffer stays capped at 10 entries even across multiple messages and calls`() {
        val extractor = NotificationExtractor()
        val store = NotificationHistoryStore(maxHistoryEntries = 10)
        val prefs = VisteonNotificationPreferences()
        var state = VisteonNotificationState(hasNotificationAccess = true, preferences = prefs)

        for (i in 1..14) {
            val ts = 1_700_002_000_000L + i * 5_000L
            val msg = (extractor.extract(
                sampleSnapshot(
                    key = "0|com.whatsapp|$i|null|100",
                    pkg = "com.whatsapp",
                    category = "msg",
                    template = null,
                    isOngoing = false,
                    postTimeMs = ts,
                    title = "User $i",
                    text = "Message $i",
                    actions = listOf("Reply"),
                    hasFullScreen = false
                ),
                prefs, null, null, ts
            ) as ExtractionOutcome.Accepted).event
            state = store.applyAcceptedEvent(state, msg)
        }
        assertEquals(10, state.history.size)
        assertEquals("User 14", state.history.first().sender)
        assertEquals("User 5", state.history.last().sender)
    }
}
