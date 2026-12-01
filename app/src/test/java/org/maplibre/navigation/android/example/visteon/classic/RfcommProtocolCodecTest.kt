package org.maplibre.navigation.android.example.visteon.classic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleNavEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.NavigationCommandHandler
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.model.VisteonLaneGuidance
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState

class RfcommProtocolCodecTest {

    private fun sampleNavState() = VisteonNavigationState(
        isNavigating = true,
        isSimulated = true,
        maneuverTypeRaw = "roundabout",
        maneuverModifierRaw = "right",
        roundaboutExitNumber = 2,
        laneGuidance = listOf(
            VisteonLaneGuidance(indications = listOf("left"), valid = false, active = false),
            VisteonLaneGuidance(indications = listOf("straight", "right"), valid = true, active = true, validIndication = "right")
        ),
        isRerouting = false,
        hasArrived = false,
        isVoiceMuted = false,
        instructionText = "Velachery Main Rd",
        upcomingStreetName = "Anna Salai — திருவல்லிக்கேணி",
        destinationName = "Café École №42 (Phoenix Marketcity)",
        stepDistanceRemainingMeters = 185.0,
        routeDistanceRemainingMeters = 2400.0,
        routeDurationRemainingSeconds = 360.0,
        currentLatitude = 13.0102,
        currentLongitude = 80.2211,
        timestampMs = 1796105000000L
    )

    @Test
    fun `complete frame and UTF-8 road and destination encode and decode accurately`() {
        val state = sampleNavState()
        val jsonBytes = BleProtocolCodec.encodeNavStateEnvelope(
            messageId = 15,
            state = state,
            maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        )
        val frame = RfcommFrameCodec.encodeFrame(jsonBytes)

        // Verify 4-byte unsigned big-endian length header
        val expectedLen = jsonBytes.size
        val encodedLen = ((frame[0].toInt() and 0xFF) shl 24) or
            ((frame[1].toInt() and 0xFF) shl 16) or
            ((frame[2].toInt() and 0xFF) shl 8) or
            (frame[3].toInt() and 0xFF)
        assertEquals(expectedLen, encodedLen)

        val decoder = RfcommFrameDecoder()
        val res = decoder.feed(frame)
        assertTrue(res.errors.isEmpty())
        assertFalse(res.fatalStreamError)
        assertEquals(1, res.frames.size)
        assertArrayEquals(jsonBytes, res.frames[0])

        val decoded = BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(res.frames[0].decodeToString())
        assertEquals("Anna Salai — திருவல்லிக்கேணி", decoded.payload.currentStreetName)
        assertEquals("Café École №42 (Phoenix Marketcity)", decoded.payload.destinationName)
        assertEquals(2, decoded.payload.roundaboutExitNumber)
        assertEquals(2, decoded.payload.laneGuidance?.size)
        assertEquals(false, decoded.payload.isVoiceMuted)
        assertEquals(false, decoded.payload.isRerouting)
        assertEquals(false, decoded.payload.hasArrived)
    }

    @Test
    fun `partial stream reads and multiple consecutive frames decode cleanly`() {
        val state1 = sampleNavState()
        val state2 = state1.copy(isRerouting = true, stepDistanceRemainingMeters = 90.0)
        val frame1 = RfcommFrameCodec.encodeFrame(
            BleProtocolCodec.encodeNavStateEnvelope(1, state1, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES)
        )
        val frame2 = RfcommFrameCodec.encodeFrame(
            BleProtocolCodec.encodeNavStateEnvelope(2, state2, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES)
        )

        // Part A: 1-byte and 2-byte partial reads across header and body
        val dPartial = RfcommFrameDecoder()
        val extracted = mutableListOf<ByteArray>()
        var idx = 0
        while (idx < frame1.size) {
            val stepSize = if (idx % 2 == 0) 1 else 2
            val end = minOf(idx + stepSize, frame1.size)
            val batch = dPartial.feed(frame1.copyOfRange(idx, end))
            assertTrue(batch.errors.isEmpty())
            extracted.addAll(batch.frames)
            idx = end
        }
        assertEquals(1, extracted.size)
        assertFalse(dPartial.hasIncompleteFrame())

        // Part B: Multiple frames concatenated in a single read
        val dMulti = RfcommFrameDecoder()
        val combined = frame1 + frame2
        val multiRes = dMulti.feed(combined)
        assertTrue(multiRes.errors.isEmpty())
        assertEquals(2, multiRes.frames.size)
        val env2 = BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(multiRes.frames[1].decodeToString())
        assertEquals(true, env2.payload.isRerouting)
    }

    @Test
    fun `invalid lengths, incomplete trailing frames, and malformed JSON are handled safely`() {
        val decoder = RfcommFrameDecoder()

        // Length 0 -> fatal error
        val zeroLen = decoder.feed(byteArrayOf(0, 0, 0, 0, 0x7B))
        assertTrue(zeroLen.fatalStreamError)
        assertTrue(zeroLen.errors.isNotEmpty())

        // Length > 4096 -> fatal error
        val hugeLen = decoder.feed(byteArrayOf(0x00, 0x00, 0x20, 0x01))
        assertTrue(hugeLen.fatalStreamError)
        assertTrue(hugeLen.errors.isNotEmpty())

        // Incomplete frame detected & safely reset
        val partial = RfcommFrameCodec.encodeFrame("{\"hello\":1}".encodeToByteArray())
        val half = decoder.feed(partial.copyOfRange(0, partial.size - 3))
        assertTrue(half.frames.isEmpty())
        assertTrue(decoder.hasIncompleteFrame())
        decoder.reset()
        assertFalse(decoder.hasIncompleteFrame())

        // Valid length framing carrying malformed JSON rejected at command dispatcher
        val badJsonFrame = RfcommFrameCodec.encodeFrame("{broken_json".encodeToByteArray())
        val okFrame = decoder.feed(badJsonFrame)
        assertEquals(1, okFrame.frames.size)

        val dispatcher = BleCommandDispatcher(object : NavigationCommandHandler {
            override fun currentNavigationState() = VisteonNavigationState.IDLE
            override fun setMuted(muted: Boolean) = NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "idle")
            override fun stopNavigation() = NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "idle")
        })
        val dispatchRes = dispatcher.dispatch(okFrame.frames[0], isAuthorizedSource = true)
        assertFalse(dispatchRes.ok)
        assertEquals(BleStatusCode.MALFORMED_REQUEST, dispatchRes.code)
    }

    @Test
    fun `write queue preserves unfinished in-flight telemetry frame while coalescing pending updates and prioritizing ACKs`() {
        val queue = RfcommWriteQueue(maxQueueSize = 8)
        val frame1 = RfcommFrameCodec.encodeFrame("{\"id\":1}".encodeToByteArray())
        val frame2 = RfcommFrameCodec.encodeFrame("{\"id\":2}".encodeToByteArray())
        val frame3 = RfcommFrameCodec.encodeFrame("{\"id\":3}".encodeToByteArray())
        val ackFrame = RfcommFrameCodec.encodeFrame("{\"ack\":99}".encodeToByteArray())

        assertTrue(queue.enqueue(1, RfcommWriteQueue.Priority.TELEMETRY, frame1))
        val inFlight = queue.takeNextToWrite()!!
        assertArrayEquals(frame1, inFlight.frameBytes)

        // Newer telemetry updates arrive while frame1 is in-flight: frame2 is coalesced by frame3, frame1 stays untouched
        assertTrue(queue.enqueue(2, RfcommWriteQueue.Priority.TELEMETRY, frame2))
        assertTrue(queue.enqueue(3, RfcommWriteQueue.Priority.TELEMETRY, frame3))
        // ACK arrives -> jumps ahead of frame3!
        assertTrue(queue.enqueue(99, RfcommWriteQueue.Priority.CONTROL, ackFrame))

        queue.finishInFlight()

        val firstOut = queue.takeNextToWrite()!!
        assertArrayEquals(ackFrame, firstOut.frameBytes)
        queue.finishInFlight()

        val secondOut = queue.takeNextToWrite()!!
        assertArrayEquals(frame3, secondOut.frameBytes)
        queue.finishInFlight()

        assertEquals(0, queue.depth())
        assertEquals(1L, queue.droppedTelemetryCount())
    }

    @Test
    fun `rfcomm self-test suite passes with command dispatch`() {
        val report = RfcommProtocolVerificationRunner.runSelfTest(sampleNavState(), messageId = 50)
        assertTrue(report.overallPassed)
        assertTrue(report.completeFramePassed)
        assertTrue(report.partialReadPassed)
        assertTrue(report.multiFramePassed)
        assertTrue(report.utf8RoadDestPassed)
        assertTrue(report.invalidLengthRejectedPassed)
        assertTrue(report.queueIntegrityPassed)
        assertTrue(report.commandRoundTripPassed)

        // Also check MUTE/STOP execution through dispatcher
        var isVoiceMutedState = false
        var active = true
        val dispatcher = BleCommandDispatcher(object : NavigationCommandHandler {
            override fun currentNavigationState() = sampleNavState().copy(isNavigating = active, isVoiceMuted = isVoiceMutedState)
            override fun setMuted(muted: Boolean): NavCommandExecutionResult {
                isVoiceMutedState = muted
                return NavCommandExecutionResult(true, BleStatusCode.OK, "Mute=$muted")
            }
            override fun stopNavigation(): NavCommandExecutionResult {
                active = false
                return NavCommandExecutionResult(true, BleStatusCode.OK, "Stopped")
            }
        })

        val muteRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(88, BleCommandName.MUTE_NAV, maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES),
            isAuthorizedSource = true
        )
        assertTrue(muteRes.ok)
        assertTrue(isVoiceMutedState)

        val stopRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(89, BleCommandName.STOP_NAV, maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES),
            isAuthorizedSource = true
        )
        assertTrue(stopRes.ok)
        assertFalse(active)
    }

    @Test
    fun `VisteonClassicConstants initializes cleanly with valid canonical RFCOMM service UUID`() {
        val expectedUuid = "7a541001-5649-5354-454f-4e5246430001"
        val actualUuid = VisteonClassicConstants.RFCOMM_SERVICE_UUID
        assertEquals(java.util.UUID.fromString(expectedUuid), actualUuid)
        assertEquals(expectedUuid, actualUuid.toString())
        assertEquals("VisteonDashboardRFCOMM", VisteonClassicConstants.RFCOMM_SERVICE_NAME)
    }
}
