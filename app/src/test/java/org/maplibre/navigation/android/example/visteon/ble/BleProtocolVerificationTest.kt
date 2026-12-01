package org.maplibre.navigation.android.example.visteon.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState

class BleProtocolVerificationTest {

    @Test
    fun `dual MTU protocol verification passes at MTU 23 and MTU 247 for active navigation`() {
        val navState = VisteonNavigationState(
            isNavigating = true,
            isSimulated = true,
            maneuverTypeRaw = "turn",
            maneuverModifierRaw = "right",
            instructionText = "Mount Road",
            upcomingStreetName = "Anna Salai",
            stepDistanceRemainingMeters = 250.0,
            formattedStepDistance = "250 m",
            routeDistanceRemainingMeters = 4100.0,
            formattedRouteDistance = "4.1 km",
            routeDurationRemainingSeconds = 540.0,
            formattedRouteDuration = "9 min",
            estimatedArrivalTimestampMs = 1796100540000L,
            formattedEstimatedArrivalTime = "1:45 pm",
            currentLatitude = 13.0604,
            currentLongitude = 80.2496,
            currentBearing = 82.0f,
            currentSpeedKmh = 36.0f,
            destinationName = "Chennai Central",
            destinationLatitude = 13.0827,
            destinationLongitude = 80.2755,
            timestampMs = 1796100000000L
        )

        val report = BleProtocolVerificationRunner.runDualMtuNavVerification(navState, baseMessageId = 10)
        assertTrue(report.overallPassed)

        // MTU 23 checks: ATT payload = 20, header = 6 => 14 payload bytes per fragment
        val m23 = report.navMtu23
        assertEquals(BleMessageType.NAV_STATE, m23.messageType)
        assertEquals(23, m23.testMtu)
        assertEquals(20, m23.attPayloadCapacityBytes)
        assertEquals(6, m23.frameHeaderBytes)
        assertTrue(m23.fragmentsGenerated > 1)
        assertEquals(m23.fragmentsGenerated, m23.fragmentsReassembled)
        assertEquals(m23.originalJsonBytes, m23.reassembledBytes)
        assertTrue(m23.exactByteEquality)
        assertTrue(m23.encodingPassed)
        assertTrue(m23.fragmentationPassed)
        assertTrue(m23.reassemblyPassed)
        assertTrue(m23.decodingPassed)

        // MTU 247 checks: ATT payload = 244, header = 6 => 238 payload bytes per fragment
        val m247 = report.navMtu247
        assertEquals(247, m247.testMtu)
        assertEquals(244, m247.attPayloadCapacityBytes)
        assertEquals(6, m247.frameHeaderBytes)
        assertTrue(m247.fragmentsGenerated < m23.fragmentsGenerated)
        assertEquals(m247.fragmentsGenerated, m247.fragmentsReassembled)
        assertEquals(m247.originalJsonBytes, m247.reassembledBytes)
        assertTrue(m247.exactByteEquality)
        assertTrue(m247.overallPassed)
    }

    @Test
    fun `protocol verification reports genuine failure when serialized payload exceeds max bounds`() {
        val oversizedDest = "X".repeat(1200)
        val oversizedState = VisteonNavigationState(
            isNavigating = true,
            destinationName = oversizedDest
        )

        val result = BleProtocolVerificationRunner.verifyNavStateAtMtu(
            state = oversizedState,
            messageId = 99,
            testMtu = VisteonBleConstants.DEFAULT_MTU
        )

        assertFalse(result.encodingPassed)
        assertFalse(result.overallPassed)
        assertFalse(result.exactByteEquality)
        assertTrue(result.failureReason?.contains("Encode error") == true)
    }
}
