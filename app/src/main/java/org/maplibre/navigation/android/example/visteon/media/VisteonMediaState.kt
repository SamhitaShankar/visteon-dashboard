package org.maplibre.navigation.android.example.visteon.media

enum class MediaPlaybackState {
    PLAYING,
    PAUSED,
    STOPPED,
    BUFFERING,
    ERROR,
    UNAVAILABLE
}

data class MediaSupportedActions(
    val canPlay: Boolean = false,
    val canPause: Boolean = false,
    val canNext: Boolean = false,
    val canPrevious: Boolean = false,
    val canSeek: Boolean = false
)

enum class ArtworkTransferState {
    UNAVAILABLE,
    IDLE,
    PREPARING,
    IN_PROGRESS,
    COMPLETE,
    CANCELED,
    ERROR
}

data class ArtworkTransferProgress(
    val state: ArtworkTransferState = ArtworkTransferState.UNAVAILABLE,
    val artworkId: String? = null,
    val totalBytes: Int = 0,
    val chunksSent: Int = 0,
    val totalChunks: Int = 0,
    val message: String = "No artwork"
)

data class MediaCommandExecutionResult(
    val dispatched: Boolean,
    val confirmedStateChanged: Boolean,
    val code: String,
    val message: String,
    val playbackState: MediaPlaybackState = MediaPlaybackState.UNAVAILABLE,
    val currentVolume: Int? = null,
    val maxVolume: Int? = null
)

data class PendingSeekState(
    val targetPositionMs: Long,
    val issuedAtElapsedMs: Long,
    val tokenId: String?,
    val trackKey: String?
)

data class ResolvedPlaybackAnchor(
    val positionMs: Long?,
    val positionTimestampMs: Long,
    val keepPendingSeek: Boolean
)

/**
 * Immutable snapshot of Android's active media playback session and audio stream volume.
 */
data class VisteonMediaState(
    val hasNotificationAccess: Boolean = false,
    val isSessionActive: Boolean = false,
    val sourcePackage: String? = null,
    val appName: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val playbackState: MediaPlaybackState = MediaPlaybackState.UNAVAILABLE,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val playbackSpeed: Float? = null,
    val positionTimestampMs: Long? = null,
    val supportedActions: MediaSupportedActions = MediaSupportedActions(),
    val currentVolume: Int = 0,
    val maxVolume: Int = 0,
    val artworkAvailable: Boolean = false,
    val artworkId: String? = null,
    val artworkWidth: Int? = null,
    val artworkHeight: Int? = null,
    val artworkSizeBytes: Int? = null,
    val timestampMs: Long = System.currentTimeMillis()
) {
    /**
     * Computes live playback position in milliseconds from the latest MediaSession anchor
     * ([positionMs] captured at monotonic [positionTimestampMs]), advancing continuously using
     * monotonic elapsed time and [playbackSpeed] only while [playbackState] is [MediaPlaybackState.PLAYING].
     */
    fun computeCurrentPositionMs(nowElapsedRealtimeMs: Long): Long {
        return calculatePlaybackPositionMs(
            isSessionActive = isSessionActive,
            playbackState = playbackState,
            positionMs = positionMs,
            durationMs = durationMs,
            playbackSpeed = playbackSpeed,
            positionTimestampMs = positionTimestampMs,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs
        )
    }

    companion object {
        const val SEEK_RECONCILE_TIMEOUT_MS = 2500L
        const val SEEK_MATCH_TOLERANCE_MS = 3000L

        /**
         * Reconciles an incoming MediaController snapshot against an in-flight user seek request
         * so stale pre-seek controller snapshots cannot briefly jump the UI backwards before
         * the media app completes the seek. Automatically clears when:
         * - Session/track changed or playback stopped/errored
         * - Pending seek timed out ([SEEK_RECONCILE_TIMEOUT_MS])
         * - Reported position arrived near [PendingSeekState.targetPositionMs]
         */
        fun reconcilePlaybackAnchor(
            pending: PendingSeekState?,
            reportedPosMs: Long?,
            reportedAnchorElapsedMs: Long,
            mappedState: MediaPlaybackState,
            currentTokenId: String?,
            currentTrackKey: String?,
            nowElapsedRealtimeMs: Long
        ): ResolvedPlaybackAnchor {
            if (pending == null) {
                return ResolvedPlaybackAnchor(reportedPosMs, reportedAnchorElapsedMs, keepPendingSeek = false)
            }
            val sameSessionAndTrack = pending.tokenId == currentTokenId && pending.trackKey == currentTrackKey
            val validState = mappedState != MediaPlaybackState.STOPPED &&
                mappedState != MediaPlaybackState.ERROR &&
                mappedState != MediaPlaybackState.UNAVAILABLE
            val withinTimeout = (nowElapsedRealtimeMs - pending.issuedAtElapsedMs) in 0L until SEEK_RECONCILE_TIMEOUT_MS

            if (!sameSessionAndTrack || !validState || !withinTimeout) {
                return ResolvedPlaybackAnchor(reportedPosMs, reportedAnchorElapsedMs, keepPendingSeek = false)
            }

            if (reportedPosMs != null &&
                kotlin.math.abs(reportedPosMs - pending.targetPositionMs) <= SEEK_MATCH_TOLERANCE_MS
            ) {
                // Player confirmed new position -> accept true player anchor cleanly
                return ResolvedPlaybackAnchor(reportedPosMs, reportedAnchorElapsedMs, keepPendingSeek = false)
            }

            // Hold pending seek target until player confirms or timeout expires
            return ResolvedPlaybackAnchor(
                positionMs = pending.targetPositionMs,
                positionTimestampMs = pending.issuedAtElapsedMs,
                keepPendingSeek = true
            )
        }

        fun calculatePlaybackPositionMs(
            isSessionActive: Boolean,
            playbackState: MediaPlaybackState,
            positionMs: Long?,
            durationMs: Long?,
            playbackSpeed: Float?,
            positionTimestampMs: Long?,
            nowElapsedRealtimeMs: Long
        ): Long {
            if (!isSessionActive || positionMs == null) return 0L
            val anchorPosMs = positionMs.coerceAtLeast(0L)
            val rawPosMs = if (playbackState == MediaPlaybackState.PLAYING) {
                val elapsedMs = if (positionTimestampMs != null && positionTimestampMs > 0L) {
                    (nowElapsedRealtimeMs - positionTimestampMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                val effectiveSpeed = playbackSpeed?.takeIf { it > 0f && it.isFinite() } ?: 1.0f
                anchorPosMs + (elapsedMs * effectiveSpeed).toLong()
            } else {
                anchorPosMs
            }
            return if (durationMs != null && durationMs > 0L) {
                rawPosMs.coerceIn(0L, durationMs)
            } else {
                rawPosMs.coerceAtLeast(0L)
            }
        }

        fun unavailable(hasPermission: Boolean, volume: Int = 0, maxVol: Int = 0): VisteonMediaState {
            return VisteonMediaState(
                hasNotificationAccess = hasPermission,
                isSessionActive = false,
                playbackState = MediaPlaybackState.UNAVAILABLE,
                currentVolume = volume,
                maxVolume = maxVol,
                timestampMs = System.currentTimeMillis()
            )
        }
    }
}
