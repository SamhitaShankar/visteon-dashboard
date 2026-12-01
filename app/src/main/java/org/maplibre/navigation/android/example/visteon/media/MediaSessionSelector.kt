package org.maplibre.navigation.android.example.visteon.media

/**
 * Pure Kotlin deterministic active MediaSession selector.
 * Prefers playing media sessions, avoids churning between equally active sessions,
 * and falls back cleanly to buffering, paused, or metadata-bearing sessions.
 */
object MediaSessionSelector {

    data class SessionCandidate(
        val tokenId: String,
        val packageName: String,
        val playbackState: MediaPlaybackState,
        val hasMetadata: Boolean,
        val lastUpdateMs: Long
    )

    fun selectBestSession(
        candidates: List<SessionCandidate>,
        currentSelectedTokenId: String?
    ): SessionCandidate? {
        if (candidates.isEmpty()) return null

        return candidates.maxWithOrNull(
            compareBy<SessionCandidate>(
                { priorityScore(it.playbackState) },
                { if (it.tokenId == currentSelectedTokenId && it.playbackState == MediaPlaybackState.PLAYING) 1 else 0 },
                { if (it.hasMetadata) 1 else 0 },
                { if (it.tokenId == currentSelectedTokenId) 1 else 0 },
                { it.lastUpdateMs }
            )
        )
    }

    private fun priorityScore(state: MediaPlaybackState): Int {
        return when (state) {
            MediaPlaybackState.PLAYING -> 5
            MediaPlaybackState.BUFFERING -> 4
            MediaPlaybackState.PAUSED -> 3
            MediaPlaybackState.STOPPED -> 2
            MediaPlaybackState.ERROR -> 1
            MediaPlaybackState.UNAVAILABLE -> 0
        }
    }
}
