package org.maplibre.navigation.android.example.visteon.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.core.models.ManeuverModifier
import org.maplibre.navigation.core.models.StepManeuver

class BleProtocolCodecTest {

    @Test
    fun `active navigation state serializes raw metric units and fragments cleanly at MTU 23`() {
        val state = VisteonNavigationState(
            isNavigating = true,
            isSimulated = true,
            maneuverType = StepManeuver.Type.TURN,
            maneuverModifier = ManeuverModifier.Type.LEFT,
            maneuverTypeRaw = "turn",
            maneuverModifierRaw = "left",
            instructionText = "Anna Salai",
            upcomingStreetName = "Mount Road",
            stepDistanceRemainingMeters = 142.7,
            formattedStepDistance = "150 m",
            routeDistanceRemainingMeters = 3450.2,
            formattedRouteDistance = "3.5 km",
            routeDurationRemainingSeconds = 420.0,
            formattedRouteDuration = "7 min",
            estimatedArrivalTimestampMs = 1796100000000L,
            formattedEstimatedArrivalTime = "11:45 am",
            currentLatitude = 13.0827,
            currentLongitude = 80.2707,
            currentBearing = 128.5f,
            currentSpeedKmh = 42.3f,
            destinationName = "Phoenix Marketcity",
            destinationLatitude = 12.9916,
            destinationLongitude = 80.2165,
            timestampMs = 1796099580000L
        )

        val encoded = BleProtocolCodec.encodeNavStateEnvelope(messageId = 17, state = state)
        val attPayload = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
        assertEquals(20, attPayload)

        val packets = BlePacketFramer.fragment(messageId = 17, payload = encoded, attPayloadSize = attPayload)
        assertTrue("Expected multi-packet fragmentation at MTU 23", packets.size > 1)
        assertTrue(packets.all { it.size <= attPayload })

        val reassembler = BlePacketReassembler()
        var completed: ByteArray? = null
        packets.forEachIndexed { idx, pkt ->
            val result = reassembler.onPacketReceived(pkt)
            if (idx < packets.lastIndex) {
                assertTrue(result is BlePacketReassembler.ReassemblyResult.Pending)
            } else {
                assertTrue(result is BlePacketReassembler.ReassemblyResult.Complete)
                completed = (result as BlePacketReassembler.ReassemblyResult.Complete).payload
            }
        }

        assertArrayEquals(encoded, completed)
        val envelope = BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(completed!!.decodeToString())
        assertEquals(VisteonBleConstants.PROTOCOL_VERSION, envelope.version)
        assertEquals(17, envelope.messageId)
        assertEquals(BleMessageType.NAV_STATE, envelope.type)
        assertEquals(142.7, envelope.payload.stepDistanceRemainingMeters!!, 0.001)
        assertEquals(3450.2, envelope.payload.routeDistanceRemainingMeters!!, 0.001)
        assertEquals(420.0, envelope.payload.routeDurationRemainingSeconds!!, 0.001)
        assertEquals(42.3f, envelope.payload.currentSpeedKmh!!, 0.001f)
        assertEquals("Phoenix Marketcity", envelope.payload.destinationName)
    }

    @Test
    fun `idle navigation state preserves nullable unknown values instead of fabricating zeros`() {
        val encoded = BleProtocolCodec.encodeNavStateEnvelope(messageId = 2, state = VisteonNavigationState.IDLE)
        val envelope = BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(encoded.decodeToString())
        assertEquals(false, envelope.payload.isNavigating)
        assertNull(envelope.payload.stepDistanceRemainingMeters)
        assertNull(envelope.payload.routeDistanceRemainingMeters)
        assertNull(envelope.payload.destinationName)
        assertNull(envelope.payload.currentSpeedKmh)
    }

    @Test
    fun `malformed, oversized, incomplete, and duplicate packets are safely rejected`() {
        val reassembler = BlePacketReassembler()

        // 1. Too short
        assertTrue(reassembler.onPacketReceived(byteArrayOf(1, 0, 1)).let {
            it is BlePacketReassembler.ReassemblyResult.Rejected
        })

        // 2. Unsupported version
        val badVer = byteArrayOf(99, 0, 5, 0, 1, 0x03, '{'.code.toByte(), '}'.code.toByte())
        assertTrue(reassembler.onPacketReceived(badVer) is BlePacketReassembler.ReassemblyResult.Rejected)

        // 3. Mismatched boundary flags (chunk 0/1 missing START/END)
        val badFlags = byteArrayOf(1, 0, 6, 0, 1, 0x00, 'a'.code.toByte())
        assertTrue(reassembler.onPacketReceived(badFlags) is BlePacketReassembler.ReassemblyResult.Rejected)

        // 4. Duplicate completed messageId rejected
        val validSingle = BlePacketFramer.fragment(messageId = 9, payload = "{\"ok\":1}".encodeToByteArray(), attPayloadSize = 64).first()
        assertTrue(reassembler.onPacketReceived(validSingle) is BlePacketReassembler.ReassemblyResult.Complete)
        assertTrue(reassembler.onPacketReceived(validSingle) is BlePacketReassembler.ReassemblyResult.Rejected)

        // 5. Reassembled message exceeding MAX_MESSAGE_BYTES rejected
        val hugeSlice = ByteArray(600) { 'A'.code.toByte() }
        val p1 = byteArrayOf(1, 0, 10, 0, 2, VisteonBleConstants.FRAME_FLAG_START.toByte()) + hugeSlice
        val p2 = byteArrayOf(1, 0, 10, 1, 2, VisteonBleConstants.FRAME_FLAG_END.toByte()) + hugeSlice
        assertTrue(reassembler.onPacketReceived(p1) is BlePacketReassembler.ReassemblyResult.Pending)
        assertTrue(reassembler.onPacketReceived(p2) is BlePacketReassembler.ReassemblyResult.Rejected)
    }

    @Test
    fun `changeSignature ignores pure timestamp updates`() {
        val a = VisteonNavigationState(isNavigating = true, stepDistanceRemainingMeters = 100.0, timestampMs = 1000L)
        val b = a.copy(timestampMs = 5000L)
        assertEquals(BleProtocolCodec.changeSignature(a), BleProtocolCodec.changeSignature(b))
    }
}
