package org.maplibre.navigation.android.example.visteon.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.media.MediaCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.media.MediaPlaybackState
import org.maplibre.navigation.android.example.visteon.media.MediaSupportedActions
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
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

        // 3. Reserved future call commands return UNSUPPORTED_COMMAND
        val callRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(22, "CALL_ANSWER"),
            isAuthorizedSource = true
        )
        assertFalse(callRes.ok)
        assertEquals(BleStatusCode.UNSUPPORTED_COMMAND, callRes.code)

        // 4. Malformed JSON rejected safely
        val malformedRes = dispatcher.dispatch("{not json".encodeToByteArray(), isAuthorizedSource = true)
        assertFalse(malformedRes.ok)
        assertEquals(BleStatusCode.MALFORMED_REQUEST, malformedRes.code)
    }

    @Test
    fun `media commands dispatch explicitly distinguish confirmation and validate arguments`() {
        val navHandler = FakeNavHandler()
        val mediaHandler = object : MediaCommandHandler {
            var state = VisteonMediaState(
                hasNotificationAccess = true,
                isSessionActive = true,
                sourcePackage = "com.spotify.music",
                appName = "Spotify",
                title = "Track A",
                artist = "Artist A",
                playbackState = MediaPlaybackState.PAUSED,
                positionMs = 15000L,
                durationMs = 180000L,
                supportedActions = MediaSupportedActions(
                    canPlay = true,
                    canPause = true,
                    canNext = true,
                    canPrevious = true,
                    canSeek = true
                ),
                currentVolume = 6,
                maxVolume = 15
            )
            var lastSeekMs: Long? = null
            var lastSetVol: Int? = null
            var getStateCalls = 0

            override fun currentMediaState(): VisteonMediaState = state

            override fun onGetMediaStateRequested(state: VisteonMediaState) {
                getStateCalls++
            }

            override fun play(): MediaCommandExecutionResult {
                return MediaCommandExecutionResult(
                    dispatched = true,
                    confirmedStateChanged = false,
                    code = BleStatusCode.OK,
                    message = "PLAY dispatched",
                    playbackState = state.playbackState
                )
            }

            override fun pause(): MediaCommandExecutionResult {
                state = state.copy(playbackState = MediaPlaybackState.PAUSED)
                return MediaCommandExecutionResult(true, true, BleStatusCode.OK, "PAUSED", MediaPlaybackState.PAUSED)
            }

            override fun next(): MediaCommandExecutionResult {
                return MediaCommandExecutionResult(true, false, BleStatusCode.OK, "NEXT dispatched")
            }

            override fun previous(): MediaCommandExecutionResult {
                return MediaCommandExecutionResult(true, false, BleStatusCode.OK, "PREV dispatched")
            }

            override fun seekTo(positionMs: Long): MediaCommandExecutionResult {
                lastSeekMs = positionMs
                return MediaCommandExecutionResult(true, false, BleStatusCode.OK, "SEEK $positionMs")
            }

            override fun volumeUp(): MediaCommandExecutionResult {
                state = state.copy(currentVolume = (state.currentVolume + 1).coerceAtMost(state.maxVolume))
                return MediaCommandExecutionResult(true, true, BleStatusCode.OK, "VOL UP", currentVolume = state.currentVolume, maxVolume = state.maxVolume)
            }

            override fun volumeDown(): MediaCommandExecutionResult {
                state = state.copy(currentVolume = (state.currentVolume - 1).coerceAtLeast(0))
                return MediaCommandExecutionResult(true, true, BleStatusCode.OK, "VOL DOWN", currentVolume = state.currentVolume, maxVolume = state.maxVolume)
            }

            override fun setVolume(volume: Int): MediaCommandExecutionResult {
                if (volume !in 0..state.maxVolume) {
                    return MediaCommandExecutionResult(false, false, BleStatusCode.MALFORMED_REQUEST, "Out of range")
                }
                lastSetVol = volume
                state = state.copy(currentVolume = volume)
                return MediaCommandExecutionResult(true, true, BleStatusCode.OK, "VOL $volume", currentVolume = volume, maxVolume = state.maxVolume)
            }
        }

        val dispatcher = BleCommandDispatcher(navHandler, mediaHandler)

        val playRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(101, BleCommandName.MEDIA_PLAY),
            isAuthorizedSource = true
        )
        assertTrue(playRes.ok)
        assertEquals("true", playRes.data["dispatched"])
        assertEquals("false", playRes.data["confirmed_state_changed"])

        val pauseRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(102, BleCommandName.MEDIA_PAUSE),
            isAuthorizedSource = true
        )
        assertTrue(pauseRes.ok)
        assertEquals("true", pauseRes.data["confirmed_state_changed"])

        assertTrue(dispatcher.dispatch(BleProtocolCodec.encodeCommandEnvelope(103, BleCommandName.MEDIA_NEXT), true).ok)
        assertTrue(dispatcher.dispatch(BleProtocolCodec.encodeCommandEnvelope(104, BleCommandName.MEDIA_PREV), true).ok)

        val badSeek = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(105, BleCommandName.MEDIA_SEEK, mapOf("pos_ms" to "-5")),
            isAuthorizedSource = true
        )
        assertFalse(badSeek.ok)
        assertEquals(BleStatusCode.MALFORMED_REQUEST, badSeek.code)

        val goodSeek = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(106, BleCommandName.MEDIA_SEEK, mapOf("pos_ms" to "42000")),
            isAuthorizedSource = true
        )
        assertTrue(goodSeek.ok)
        assertEquals(42000L, mediaHandler.lastSeekMs)

        val getStateRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(107, BleCommandName.MEDIA_GET_STATE),
            isAuthorizedSource = true
        )
        assertTrue(getStateRes.ok)
        assertEquals(1, mediaHandler.getStateCalls)
        assertEquals("Track A", getStateRes.mediaState?.title)

        assertTrue(dispatcher.dispatch(BleProtocolCodec.encodeCommandEnvelope(108, BleCommandName.MEDIA_VOLUME_UP), true).ok)
        assertEquals(7, mediaHandler.state.currentVolume)

        assertTrue(dispatcher.dispatch(BleProtocolCodec.encodeCommandEnvelope(109, BleCommandName.MEDIA_VOLUME_DOWN), true).ok)
        assertEquals(6, mediaHandler.state.currentVolume)

        val setVolOk = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(110, BleCommandName.MEDIA_SET_VOLUME, mapOf("level" to "11")),
            isAuthorizedSource = true
        )
        assertTrue(setVolOk.ok)
        assertEquals(11, mediaHandler.lastSetVol)

        val setVolMissing = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(111, BleCommandName.MEDIA_SET_VOLUME),
            isAuthorizedSource = true
        )
        assertFalse(setVolMissing.ok)
        assertEquals(BleStatusCode.MALFORMED_REQUEST, setVolMissing.code)
    }
}
