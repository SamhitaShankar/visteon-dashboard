package org.maplibre.navigation.android.example.visteon.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisteonMusicSessionAndLabelTest {

    @Test
    fun `MediaSessionSelector retains paused and playing sessions but drops stopped and unavailable sessions`() {
        val stopped = MediaSessionSelector.SessionCandidate(
            tokenId = "tok-stop",
            packageName = "com.spotify.music",
            playbackState = MediaPlaybackState.STOPPED,
            hasMetadata = true,
            lastUpdateMs = 900L
        )
        val unavailable = MediaSessionSelector.SessionCandidate(
            tokenId = "tok-none",
            packageName = "org.videolan.vlc",
            playbackState = MediaPlaybackState.UNAVAILABLE,
            hasMetadata = false,
            lastUpdateMs = 950L
        )
        val paused = MediaSessionSelector.SessionCandidate(
            tokenId = "tok-paused",
            packageName = "com.google.android.apps.youtube.music",
            playbackState = MediaPlaybackState.PAUSED,
            hasMetadata = true,
            lastUpdateMs = 400L
        )

        assertFalse(MediaSessionSelector.isValidSessionCandidate(stopped))
        assertFalse(MediaSessionSelector.isValidSessionCandidate(unavailable))
        assertTrue(MediaSessionSelector.isValidSessionCandidate(paused))

        // Stopped/unavailable current session falls back to remaining valid paused session
        val switched = MediaSessionSelector.selectBestSession(
            listOf(stopped, unavailable, paused),
            currentSelectedTokenId = stopped.tokenId
        )
        assertEquals("tok-paused", switched?.tokenId)

        // When no valid session remains, selector returns null so UI clears to empty state
        assertNull(
            MediaSessionSelector.selectBestSession(
                listOf(stopped, unavailable),
                currentSelectedTokenId = stopped.tokenId
            )
        )
    }

    @Test
    fun `VisteonMediaState unavailable clears stale metadata, artwork, and session-specific controls`() {
        val emptyWithPerm = VisteonMediaState.unavailable(hasPermission = true, volume = 7, maxVol = 15)
        assertTrue(emptyWithPerm.hasNotificationAccess)
        assertFalse(emptyWithPerm.isSessionActive)
        assertNull(emptyWithPerm.title)
        assertNull(emptyWithPerm.artist)
        assertNull(emptyWithPerm.album)
        assertNull(emptyWithPerm.sourcePackage)
        assertNull(emptyWithPerm.appName)
        assertFalse(emptyWithPerm.artworkAvailable)
        assertNull(emptyWithPerm.artworkId)
        assertFalse(emptyWithPerm.supportedActions.canPlay)
        assertFalse(emptyWithPerm.supportedActions.canPause)
        assertFalse(emptyWithPerm.supportedActions.canSeek)
        assertEquals(0L, emptyWithPerm.computeCurrentPositionMs(5000L))
        assertEquals(7, emptyWithPerm.currentVolume)

        val revokedPerm = VisteonMediaState.unavailable(hasPermission = false, volume = 7, maxVol = 15)
        assertFalse(revokedPerm.hasNotificationAccess)
        assertFalse(revokedPerm.isSessionActive)
    }

    @Test
    fun `MediaAppLabelResolver prefers valid PackageManager label, maps known players, and never exposes raw packages`() {
        // 1. Valid PackageManager label wins
        assertEquals(
            "Custom Player",
            MediaAppLabelResolver.resolveDisplayName("com.example.custom", "Custom Player")
        )

        // 2. When Android 11+ package visibility blocks PM (label missing or raw package ID), known media apps resolve cleanly
        assertEquals("Spotify", MediaAppLabelResolver.resolveDisplayName("com.spotify.music", null))
        assertEquals("Spotify", MediaAppLabelResolver.resolveDisplayName("com.spotify.music", "com.spotify.music"))
        assertEquals(
            "YouTube Music",
            MediaAppLabelResolver.resolveDisplayName("com.google.android.apps.youtube.music", null)
        )
        assertEquals("VLC", MediaAppLabelResolver.resolveDisplayName("org.videolan.vlc", null))

        // 3. Unknown packages fall back strictly to "Media player" instead of raw package identifier
        assertEquals(
            "Media player",
            MediaAppLabelResolver.resolveDisplayName("com.unknown.audioplayer", null)
        )
        assertEquals(
            "Media player",
            MediaAppLabelResolver.safeUiAppName("com.unknown.audioplayer", "com.unknown.audioplayer")
        )
        assertEquals(
            "Media player",
            MediaAppLabelResolver.safeUiAppName(null, null)
        )
    }
}
