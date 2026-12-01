package org.maplibre.navigation.android.example.visteon.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleGattOperationQueue
import org.maplibre.navigation.android.example.visteon.ble.BleMessageType
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationEventEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationStateEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BlePacketFramer
import org.maplibre.navigation.android.example.visteon.ble.BlePacketReassembler
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameCodec
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameDecoder
import org.maplibre.navigation.android.example.visteon.classic.RfcommWriteQueue
import org.maplibre.navigation.android.example.visteon.classic.VisteonClassicConstants

class VisteonNotificationProtocolTest {

    private fun sampleSnapshot(
        key: String = "0|com.whatsapp|1|null|100",
        pkg: String = "com.whatsapp",
        appLabel: String = "WhatsApp",
        category: String? = "msg",
        template: String? = null,
        channelId: String? = "messages",
        flags: Int = 0,
        isOngoing: Boolean = false,
        hasMediaSession: Boolean = false,
        postTimeMs: Long = 1000L,
        title: String? = "Asha",
        text: String? = "Turn left after signal",
        convTitle: String? = null,
        isGroup: Boolean = false,
        latestSender: String? = "Asha",
        latestText: String? = "Turn left after signal",
        actions: List<String> = listOf("Reply", "Mark as read"),
        hasFullScreen: Boolean = false
    ) = RawNotificationSnapshot(
        systemKey = key,
        packageName = pkg,
        appLabel = appLabel,
        category = category,
        templateClassName = template,
        channelId = channelId,
        flags = flags,
        isOngoing = isOngoing,
        hasMediaSession = hasMediaSession,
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
    fun `extractor accepts supported apps, rejects promo media summaries, and avoids false call classification`() {
        val extractor = NotificationExtractor()
        val prefs = VisteonNotificationPreferences()

        // 1. Default SMS + WhatsApp + Instagram accepted cleanly
        val sms = extractor.extract(
            sampleSnapshot(key = "k1", pkg = "com.example.sms", appLabel = "Messages", title = "+155501", latestSender = "+155501", latestText = "See you at 6"),
            prefs, defaultSmsPackage = "com.example.sms", defaultDialerPackage = "com.example.dialer", nowMs = 10_000L
        )
        assertTrue(sms is ExtractionOutcome.Accepted)
        assertEquals(SupportedAppCategory.SMS, (sms as ExtractionOutcome.Accepted).event.appCategory)

        val igGroup = extractor.extract(
            sampleSnapshot(
                key = "k2",
                pkg = "com.instagram.android",
                appLabel = "Instagram",
                title = "Maya",
                convTitle = "Roadtrip Chat",
                isGroup = true,
                latestSender = "Maya",
                latestText = "I will call you at 7pm" // ambiguous text must NOT become CALL_ALERT!
            ),
            prefs, defaultSmsPackage = "com.example.sms", defaultDialerPackage = "com.example.dialer", nowMs = 10_100L
        )
        assertTrue(igGroup is ExtractionOutcome.Accepted)
        val igEvt = (igGroup as ExtractionOutcome.Accepted).event
        assertEquals(SupportedAppCategory.INSTAGRAM, igEvt.appCategory)
        assertEquals(NotificationEventType.MESSAGE, igEvt.eventType)
        assertEquals("Roadtrip Chat", igEvt.groupName)

        // 2. Unrelated app, group summary, media notification, promo category rejected
        assertTrue(
            extractor.extract(
                sampleSnapshot(key = "k3", pkg = "com.random.game", appLabel = "Game"),
                prefs, "com.example.sms", "com.example.dialer", 10_200L
            ) is ExtractionOutcome.Filtered
        )
        assertTrue(
            extractor.extract(
                sampleSnapshot(key = "k4", flags = NotificationExtractor.FLAG_GROUP_SUMMARY),
                prefs, "com.example.sms", "com.example.dialer", 10_300L
            ) is ExtractionOutcome.Filtered
        )
        assertTrue(
            extractor.extract(
                sampleSnapshot(key = "k5", hasMediaSession = true, category = "transport"),
                prefs, "com.example.sms", "com.example.dialer", 10_400L
            ) is ExtractionOutcome.Filtered
        )
        assertTrue(
            extractor.extract(
                sampleSnapshot(key = "k6", category = "promo"),
                prefs, "com.example.sms", "com.example.dialer", 10_500L
            ) is ExtractionOutcome.Filtered
        )

        // 3. Structured incoming cellular call recognized reliably with HIGH_CALL priority
        val dialerCall = extractor.extract(
            sampleSnapshot(
                key = "k7",
                pkg = "com.example.dialer",
                appLabel = "Phone",
                category = "call",
                template = "android.app.Notification\$CallStyle",
                title = "Dad",
                text = "Incoming call",
                latestSender = null,
                latestText = null,
                actions = listOf("Answer", "Decline"),
                hasFullScreen = true,
                isOngoing = true
            ),
            prefs, "com.example.sms", "com.example.dialer", 10_600L
        )
        assertTrue(dialerCall is ExtractionOutcome.Accepted)
        val callEvt = (dialerCall as ExtractionOutcome.Accepted).event
        assertEquals(NotificationEventType.CALL_ALERT, callEvt.eventType)
        assertEquals(NotificationPriority.HIGH_CALL, callEvt.priority)
        assertEquals("RINGING", callEvt.callState)
    }

    @Test
    fun `duplicate suppression and reconnect key seeding work cleanly`() {
        val extractor = NotificationExtractor(duplicateWindowMs = 15_000L)
        val prefs = VisteonNotificationPreferences()

        // Seed pre-existing tray notification on listener reconnect -> skipped cleanly
        extractor.seedExistingKeys(listOf("old-key-1"))
        val skippedOld = extractor.extract(
            sampleSnapshot(key = "old-key-1"),
            prefs, null, null, nowMs = 10_000L
        )
        assertTrue(skippedOld is ExtractionOutcome.Filtered)

        // Fresh post accepted once, immediate duplicate suppressed, updated text accepted
        val first = extractor.extract(
            sampleSnapshot(key = "wa-1", latestText = "On the way"),
            prefs, null, null, nowMs = 10_500L
        )
        assertTrue(first is ExtractionOutcome.Accepted)

        val dup = extractor.extract(
            sampleSnapshot(key = "wa-1", latestText = "On the way"),
            prefs, null, null, nowMs = 12_000L
        )
        assertTrue(dup is ExtractionOutcome.Duplicate)

        val updated = extractor.extract(
            sampleSnapshot(key = "wa-1", latestText = "Parked outside"),
            prefs, null, null, nowMs = 12_500L
        )
        assertTrue(updated is ExtractionOutcome.Accepted)
    }

    @Test
    fun `privacy filtering strips sensitive fields before Bluetooth serialization and respects bounded expiry`() {
        val rawEvent = VisteonNotificationEvent(
            eventId = "e-100",
            systemKeyHash = "h1",
            packageName = "com.whatsapp",
            appName = "WhatsApp",
            appCategory = SupportedAppCategory.WHATSAPP,
            eventType = NotificationEventType.MESSAGE,
            priority = NotificationPriority.NORMAL_MESSAGE,
            sender = "Secret Sender",
            preview = "OTP is 123456",
            groupName = "Family",
            timestampMs = 1000L,
            expiresAtMs = 6000L
        )

        // SENDER_ONLY strips preview
        val senderOnlyJson = BleProtocolCodec.encodeNotificationEventEnvelope(
            messageId = 1,
            event = rawEvent,
            op = "POST",
            prefs = VisteonNotificationPreferences(privacyMode = NotificationPrivacyMode.SENDER_ONLY),
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES,
            nowMs = 2000L
        ).decodeToString()
        val decodedSenderOnly = BleProtocolCodec.json.decodeFromString<BleNotificationEventEnvelope>(senderOnlyJson)
        assertEquals("Secret Sender", decodedSenderOnly.payload.sender)
        assertNull(decodedSenderOnly.payload.preview)
        assertFalse(senderOnlyJson.contains("OTP is 123456"))

        // APP_ONLY strips sender, group, and preview before wire bytes
        val appOnlyJson = BleProtocolCodec.encodeNotificationEventEnvelope(
            messageId = 2,
            event = rawEvent,
            op = "POST",
            prefs = VisteonNotificationPreferences(privacyMode = NotificationPrivacyMode.APP_ONLY),
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES,
            nowMs = 2000L
        ).decodeToString()
        val decodedAppOnly = BleProtocolCodec.json.decodeFromString<BleNotificationEventEnvelope>(appOnlyJson)
        assertNull(decodedAppOnly.payload.sender)
        assertNull(decodedAppOnly.payload.preview)
        assertNull(decodedAppOnly.payload.groupName)
        assertEquals("WhatsApp", decodedAppOnly.payload.appName)

        // Expiry check: notif_state excludes expired messages upon reconnect while retaining active call priority
        val activeCall = rawEvent.copy(
            eventId = "call-1",
            eventType = NotificationEventType.CALL_ALERT,
            priority = NotificationPriority.HIGH_CALL,
            sender = "Mom",
            preview = "Incoming call",
            groupName = null,
            callState = "RINGING",
            expiresAtMs = 60_000L
        )
        val notifState = VisteonNotificationState(
            hasNotificationAccess = true,
            preferences = VisteonNotificationPreferences(privacyMode = NotificationPrivacyMode.SENDER_AND_PREVIEW),
            activeCall = activeCall,
            activeMessage = rawEvent
        )
        assertEquals("call-1", notifState.primaryActiveAlert(nowMs = 3000L)?.eventId)

        val stateBytesAt7s = BleProtocolCodec.encodeNotificationStateEnvelope(
            messageId = 3,
            state = notifState,
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES,
            nowMs = 7000L // past rawEvent.expiresAtMs=6000L
        )
        val decodedState = BleProtocolCodec.json.decodeFromString<BleNotificationStateEnvelope>(stateBytesAt7s.decodeToString())
        assertEquals(BleMessageType.NOTIF_STATE, decodedState.type)
        assertNotNull(decodedState.payload.activeCall)
        assertNull(decodedState.payload.activeMessage) // expired message excluded cleanly
    }

    @Test
    fun `notification frames round-trip over RFCOMM and BLE MTU 23 and preempt artwork without starving nav or control`() {
        val sampleEvent = VisteonNotificationEvent(
            eventId = "notif-rf-1",
            systemKeyHash = "h9",
            packageName = "com.whatsapp",
            appName = "WhatsApp",
            appCategory = SupportedAppCategory.WHATSAPP,
            eventType = NotificationEventType.CALL_ALERT,
            priority = NotificationPriority.HIGH_CALL,
            sender = "Rohan",
            preview = "Incoming call",
            callState = "RINGING",
            timestampMs = 5000L,
            expiresAtMs = 65_000L
        )
        val prefs = VisteonNotificationPreferences()

        // 1. BLE MTU 23 fragmentation/reassembly
        val bleBytes = BleProtocolCodec.encodeNotificationEventEnvelope(
            11, sampleEvent, "POST", prefs, VisteonBleConstants.MAX_MESSAGE_BYTES, nowMs = 5500L
        )
        val att = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
        val pkts = BlePacketFramer.fragment(11, bleBytes, att)
        val bleReasm = BlePacketReassembler()
        var outBle: ByteArray? = null
        pkts.forEach { p ->
            val res = bleReasm.onPacketReceived(p)
            if (res is BlePacketReassembler.ReassemblyResult.Complete) outBle = res.payload
        }
        assertTrue(outBle?.contentEquals(bleBytes) == true)

        // 2. RFCOMM framing round-trip
        val rfBytes = BleProtocolCodec.encodeNotificationEventEnvelope(
            12, sampleEvent, "POST", prefs, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES, nowMs = 5500L
        )
        val decodedRf = RfcommFrameDecoder().feed(RfcommFrameCodec.encodeFrame(rfBytes))
        assertEquals(1, decodedRf.frames.size)
        assertTrue(decodedRf.frames[0].contentEquals(rfBytes))

        // 3. Queue priority check: CONTROL > TELEMETRY > NOTIFICATION > MEDIA > ARTWORK
        val rfQueue = RfcommWriteQueue(maxQueueSize = 10)
        assertTrue(rfQueue.enqueue(1, RfcommWriteQueue.Priority.ARTWORK, byteArrayOf(1)))
        assertTrue(rfQueue.enqueue(2, RfcommWriteQueue.Priority.MEDIA, byteArrayOf(2)))
        assertTrue(rfQueue.enqueue(3, RfcommWriteQueue.Priority.NOTIFICATION, byteArrayOf(3)))
        assertTrue(rfQueue.enqueue(4, RfcommWriteQueue.Priority.TELEMETRY, byteArrayOf(4)))
        assertTrue(rfQueue.enqueue(5, RfcommWriteQueue.Priority.CONTROL, byteArrayOf(5)))

        val rfOrder = mutableListOf<Int>()
        while (true) {
            val item = rfQueue.takeNextToWrite() ?: break
            rfOrder.add(item.id)
            rfQueue.finishInFlight(true)
        }
        assertEquals(listOf(5, 4, 3, 2, 1), rfOrder)

        val bleQueue = BleGattOperationQueue(maxQueueSize = 16, operationTimeoutMs = 5_000L)
        val bleOrder = mutableListOf<String>()
        bleQueue.enqueue("seed", BleGattOperationQueue.Priority.CONTROL, execute = { bleOrder.add("seed"); true })
        bleQueue.enqueue("art-0", BleGattOperationQueue.Priority.ARTWORK, groupId = 1, execute = { bleOrder.add("art-0"); true })
        bleQueue.enqueue("notif-0", BleGattOperationQueue.Priority.NOTIFICATION, groupId = 2, execute = { bleOrder.add("notif-0"); true })
        bleQueue.enqueue("nav-0", BleGattOperationQueue.Priority.TELEMETRY, groupId = 3, execute = { bleOrder.add("nav-0"); true })
        bleQueue.enqueue("ctrl-0", BleGattOperationQueue.Priority.CONTROL, execute = { bleOrder.add("ctrl-0"); true })
        repeat(5) { bleQueue.onOperationCompleted(true) }
        assertEquals(listOf("seed", "ctrl-0", "nav-0", "notif-0", "art-0"), bleOrder)
    }
}
