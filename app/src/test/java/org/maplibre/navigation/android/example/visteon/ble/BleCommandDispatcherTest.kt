package org.maplibre.navigation.android.example.visteon.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState

class BleCommandDispatcherTest {

    private class FakeNavHandler : NavigationCommandHandler {
        var navState = VisteonNavigationState.IDLE
        var mutedCalls = mutableListOf<Boolean>()
        var stopCalls = 0
        var getNavTriggers = 0

        override fun currentNavigationState(): VisteonNavigationState = navState

        override fun onGetNavRequested(state: VisteonNavigationState) {
            getNavTriggers++
        }

        override fun setMuted(muted: Boolean): NavCommandExecutionResult {
            mutedCalls.add(muted)
            return if (navState.isNavigating) {
                NavCommandExecutionResult(true, BleStatusCode.OK, "Mute=$muted applied")
            } else {
                NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "Inactive navigation")
            }
        }

        override fun stopNavigation(): NavCommandExecutionResult {
            stopCalls++
            return if (navState.isNavigating) {
                navState = VisteonNavigationState.IDLE
                NavCommandExecutionResult(true, BleStatusCode.OK, "Stopped")
            } else {
                NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "Inactive navigation")
            }
        }
    }

    @Test
    fun `PING and GET_NAV succeed and return explicit results`() {
        val handler = FakeNavHandler().apply {
            navState = VisteonNavigationState(isNavigating = true, destinationName = "Marina Beach")
        }
        val dispatcher = BleCommandDispatcher(handler)

        val pingRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(1, BleCommandName.PING),
            isAuthorizedSource = true
        )
        assertTrue(pingRes.ok)
        assertEquals(BleStatusCode.OK, pingRes.code)
        assertEquals("pong", pingRes.message)
        assertEquals("true", pingRes.data["nav_active"])

        val getNavRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(2, BleCommandName.GET_NAV),
            isAuthorizedSource = true
        )
        assertTrue(getNavRes.ok)
        assertEquals(1, handler.getNavTriggers)
        assertNotNull(getNavRes.navState)
        assertEquals("Marina Beach", getNavRes.navState?.destinationName)
    }

    @Test
    fun `MUTE_NAV UNMUTE_NAV STOP_NAV fail explicitly when inactive and succeed when active`() {
        val handler = FakeNavHandler()
        val dispatcher = BleCommandDispatcher(handler)

        // Inactive navigation -> must NEVER report success
        val muteIdle = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(10, BleCommandName.MUTE_NAV),
            isAuthorizedSource = true
        )
        assertFalse(muteIdle.ok)
        assertEquals(BleStatusCode.INVALID_STATE, muteIdle.code)

        // Activate navigation -> MUTE, UNMUTE, STOP should execute and return OK
        handler.navState = VisteonNavigationState(isNavigating = true)
        val muteActive = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(11, BleCommandName.MUTE_NAV),
            isAuthorizedSource = true
        )
        assertTrue(muteActive.ok)
        assertEquals(BleStatusCode.OK, muteActive.code)

        val unmuteActive = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(12, BleCommandName.UNMUTE_NAV),
            isAuthorizedSource = true
        )
        assertTrue(unmuteActive.ok)

        val stopActive = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(13, BleCommandName.STOP_NAV),
            isAuthorizedSource = true
        )
        assertTrue(stopActive.ok)
        assertFalse(handler.navState.isNavigating)
        assertEquals(1, handler.stopCalls)
    }

    @Test
    fun `unauthorized, duplicate, reserved, and malformed commands are handled safely`() {
        val handler = FakeNavHandler().apply {
            navState = VisteonNavigationState(isNavigating = true)
        }
        val dispatcher = BleCommandDispatcher(handler)

        // 1. Unauthorized sender rejected without touching navigation handler
        val unauth = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(20, BleCommandName.STOP_NAV),
            isAuthorizedSource = false
        )
        assertFalse(unauth.ok)
        assertEquals(BleStatusCode.UNAUTHORIZED, unauth.code)
        assertEquals(0, handler.stopCalls)

        // 2. Duplicate command request ID must execute at most once
        val firstMute = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(21, BleCommandName.MUTE_NAV),
            isAuthorizedSource = true
        )
        assertTrue(firstMute.ok)
        val dupMute = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(21, BleCommandName.MUTE_NAV),
            isAuthorizedSource = true
        )
        assertFalse(dupMute.ok)
        assertEquals(BleStatusCode.DUPLICATE_COMMAND, dupMute.code)
        assertEquals(1, handler.mutedCalls.size)

        // 3. Reserved future media/call commands return UNSUPPORTED_COMMAND
        val mediaRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(22, "MEDIA_PLAY"),
            isAuthorizedSource = true
        )
        assertFalse(mediaRes.ok)
        assertEquals(BleStatusCode.UNSUPPORTED_COMMAND, mediaRes.code)

        val callRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(23, "CALL_ANSWER"),
            isAuthorizedSource = true
        )
        assertFalse(callRes.ok)
        assertEquals(BleStatusCode.UNSUPPORTED_COMMAND, callRes.code)

        // 4. Malformed JSON rejected safely
        val malformedRes = dispatcher.dispatch("{not json".encodeToByteArray(), isAuthorizedSource = true)
        assertFalse(malformedRes.ok)
        assertEquals(BleStatusCode.MALFORMED_REQUEST, malformedRes.code)
    }
}
