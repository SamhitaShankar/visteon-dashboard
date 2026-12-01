package org.maplibre.navigation.android.example.visteon.media

import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkChunkPayload
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkEndPayload
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkMetaPayload
import org.maplibre.navigation.android.example.visteon.ble.BleGattOperationQueue
import org.maplibre.navigation.android.example.visteon.ble.BleMediaEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleMessageType
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.classic.RfcommWriteQueue
import org.maplibre.navigation.android.example.visteon.classic.VisteonClassicConstants

class VisteonMediaProtocolTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `media_state encodes cleanly and coalesces steady playback clock ticks`() {
        val base = VisteonMediaState(
            hasNotificationAccess = true,
            isSessionActive = true,
            sourcePackage = "com.spotify.music",
            appName = "Spotify",
            title = "Nightcall",
            artist = "Kavinsky",
            album = "OutRun",
            playbackState = MediaPlaybackState.PLAYING,
            positionMs = 10_000L,
            durationMs = 258_000L,
            playbackSpeed = 1.0f,
            positionTimestampMs = 1_000_000L,
            supportedActions = MediaSupportedActions(
                canPlay = false,
                canPause = true,
                canNext = true,
                canPrevious = true,
                canSeek = true
            ),
            currentVolume = 8,
            maxVolume = 15,
            artworkAvailable = true,
            artworkId = "deadbeef01234567"
        )

        val encoded = BleProtocolCodec.encodeMediaStateEnvelope(
            messageId = 7,
            state = base,
            maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        )
        val header = BleProtocolCodec.decodeHeader(encoded, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES).getOrThrow()
        assertEquals(BleMessageType.MEDIA_STATE, header.type)
        val decoded = json.decodeFromString<BleMediaEnvelope>(encoded.decodeToString())
        assertEquals("Nightcall", decoded.payload.title)
        assertEquals("Kavinsky", decoded.payload.artist)
        assertEquals(8, decoded.payload.currentVolume)
        assertEquals(15, decoded.payload.maxVolume)
        assertTrue(decoded.payload.supportedActions.canPause)

        // +3s later at 1.0x speed keeps anchor unchanged -> identical signature (no spam)
        val tickForward = base.copy(
            positionMs = 13_000L,
            positionTimestampMs = 1_003_000L
        )
        assertEquals(
            BleProtocolCodec.mediaChangeSignature(base),
            BleProtocolCodec.mediaChangeSignature(tickForward)
        )

        // User seek breaks anchor -> signature changes immediately
        val seeked = base.copy(
            positionMs = 95_000L,
            positionTimestampMs = 1_003_000L
        )
        assertNotEquals(
            BleProtocolCodec.mediaChangeSignature(base),
            BleProtocolCodec.mediaChangeSignature(seeked)
        )
    }

    @Test
    fun `MediaSessionSelector picks playing session cleanly and avoids flapping`() {
        val paused = MediaSessionSelector.SessionCandidate(
            tokenId = "tok-1",
            packageName = "com.app.one",
            playbackState = MediaPlaybackState.PAUSED,
            hasMetadata = true,
            lastUpdateMs = 500L
        )
        val playingOld = MediaSessionSelector.SessionCandidate(
            tokenId = "tok-2",
            packageName = "com.app.two",
            playbackState = MediaPlaybackState.PLAYING,
            hasMetadata = true,
            lastUpdateMs = 400L
        )
        val playingNew = MediaSessionSelector.SessionCandidate(
            tokenId = "tok-3",
            packageName = "com.app.three",
            playbackState = MediaPlaybackState.PLAYING,
            hasMetadata = true,
            lastUpdateMs = 900L
        )

        // PLAYING wins over newer PAUSED
        val bestOverPaused = MediaSessionSelector.selectBestSession(
            listOf(paused, playingOld),
            currentSelectedTokenId = paused.tokenId
        )
        assertEquals("tok-2", bestOverPaused?.tokenId)

        // Currently selected PLAYING session is retained cleanly to prevent UI flapping
        val sticky = MediaSessionSelector.selectBestSession(
            listOf(playingOld, playingNew),
            currentSelectedTokenId = playingOld.tokenId
        )
        assertEquals("tok-2", sticky?.tokenId)
    }

    @Test
    fun `bounded artwork chunking and SHA-256 reassembly verify valid, corrupted, and canceled flows`() {
        val sampleBytes = ByteArray(1500) { idx -> ((idx * 31) and 0xFF).toByte() }
        val sha = VisteonArtworkProcessor.sha256Hex(sampleBytes)
        val artId = sha.take(16)

        // BLE limit: max 450 B raw -> 4 chunks
        val bleChunks = VisteonArtworkProcessor.chunkArtworkBytes(
            sampleBytes,
            VisteonArtworkProcessor.BLE_RAW_CHUNK_BYTES
        )
        assertEquals(4, bleChunks.size)
        bleChunks.forEach { b64 ->
            assertTrue(VisteonArtworkProcessor.decodeBase64(b64).size <= VisteonArtworkProcessor.BLE_RAW_CHUNK_BYTES)
        }

        // Verify envelope sizes fit inside protocol bounds
        val metaBytes = BleProtocolCodec.encodeArtworkMetaEnvelope(
            1,
            BleArtworkMetaPayload(artId, "image/jpeg", sampleBytes.size, 256, 256, bleChunks.size, 450, sha),
            VisteonBleConstants.MAX_MESSAGE_BYTES
        )
        assertTrue(metaBytes.size <= VisteonBleConstants.MAX_MESSAGE_BYTES)

        val reassembler = ArtworkTransferReassembler()
        assertTrue(reassembler.onMeta(artId, sampleBytes.size, bleChunks.size, sha))
        bleChunks.forEachIndexed { seq, b64 ->
            val chunkBytes = BleProtocolCodec.encodeArtworkChunkEnvelope(
                2 + seq,
                BleArtworkChunkPayload(artId, seq, bleChunks.size, b64),
                VisteonBleConstants.MAX_MESSAGE_BYTES
            )
            assertTrue(chunkBytes.size <= VisteonBleConstants.MAX_MESSAGE_BYTES)
            assertTrue(reassembler.onChunk(artId, seq, bleChunks.size, b64))
        }
        val complete = reassembler.onEnd(artId, "COMPLETE")
        assertTrue(complete.isSuccess)
        assertArrayEquals(sampleBytes, complete.getOrNull())

        // End envelope fits cleanly too
        val endBytes = BleProtocolCodec.encodeArtworkEndEnvelope(
            10,
            BleArtworkEndPayload(artId, "COMPLETE", bleChunks.size),
            VisteonBleConstants.MAX_MESSAGE_BYTES
        )
        assertTrue(endBytes.size <= VisteonBleConstants.MAX_MESSAGE_BYTES)

        // Corrupted payload hash mismatch must fail cleanly
        val corruptReassembler = ArtworkTransferReassembler()
        assertTrue(corruptReassembler.onMeta(artId, sampleBytes.size, bleChunks.size, "0".repeat(64)))
        bleChunks.forEachIndexed { seq, b64 ->
            assertTrue(corruptReassembler.onChunk(artId, seq, bleChunks.size, b64))
        }
        assertTrue(corruptReassembler.onEnd(artId, "COMPLETE").isFailure)

        // CANCELED transfer must fail cleanly (discard partial image)
        val canceledReassembler = ArtworkTransferReassembler()
        assertTrue(canceledReassembler.onMeta(artId, sampleBytes.size, bleChunks.size, sha))
        assertTrue(canceledReassembler.onChunk(artId, 0, bleChunks.size, bleChunks[0]))
        val canceled = canceledReassembler.onEnd(artId, "CANCELED")
        assertTrue(canceled.isFailure)
    }

    @Test
    fun `RfcommWriteQueue and BleGattOperationQueue preempt artwork behind control and telemetry`() {
        // 1. RFCOMM queue ordering + MEDIA coalescing
        val rfcommQueue = RfcommWriteQueue(maxQueueSize = 8)
        assertTrue(rfcommQueue.enqueue(1, RfcommWriteQueue.Priority.ARTWORK, byteArrayOf(1)))
        assertTrue(rfcommQueue.enqueue(2, RfcommWriteQueue.Priority.MEDIA, byteArrayOf(2)))
        assertTrue(rfcommQueue.enqueue(3, RfcommWriteQueue.Priority.MEDIA, byteArrayOf(3))) // coalesces #2
        assertTrue(rfcommQueue.enqueue(4, RfcommWriteQueue.Priority.TELEMETRY, byteArrayOf(4)))
        assertTrue(rfcommQueue.enqueue(5, RfcommWriteQueue.Priority.CONTROL, byteArrayOf(5)))

        val order = mutableListOf<Int>()
        while (true) {
            val next = rfcommQueue.takeNextToWrite() ?: break
            order.add(next.id)
            rfcommQueue.finishInFlight(true)
        }
        // CONTROL(5) -> TELEMETRY(4) -> latest MEDIA(3) -> ARTWORK(1)
        assertEquals(listOf(5, 4, 3, 1), order)

        // 2. BLE GATT queue ordering: hold slot with dummy op, enqueue ARTWORK, TELEMETRY, CONTROL
        val executedTags = mutableListOf<String>()
        val bleQueue = BleGattOperationQueue(maxQueueSize = 16, operationTimeoutMs = 5_000L)
        assertTrue(bleQueue.enqueue("seed-op", BleGattOperationQueue.Priority.CONTROL, execute = {
            executedTags.add("seed-op")
            true
        }))
        assertTrue(bleQueue.enqueue("artwork-chunk-0", BleGattOperationQueue.Priority.ARTWORK, groupId = 10, execute = {
            executedTags.add("artwork-chunk-0")
            true
        }))
        assertTrue(bleQueue.enqueue("nav-telemetry", BleGattOperationQueue.Priority.TELEMETRY, groupId = 11, execute = {
            executedTags.add("nav-telemetry")
            true
        }))
        assertTrue(bleQueue.enqueue("cmd-ack", BleGattOperationQueue.Priority.CONTROL, execute = {
            executedTags.add("cmd-ack")
            true
        }))

        // Drain all 3 queued ops after seed-op completes
        repeat(4) {
            bleQueue.onOperationCompleted(true)
        }
        assertNotNull(executedTags)
        assertFalse(executedTags.isEmpty())
        assertEquals(listOf("seed-op", "cmd-ack", "nav-telemetry", "artwork-chunk-0"), executedTags)
    }

    @Test
    fun `playback position calculation extrapolates monotonically, pauses, seeks, and clamps cleanly`() {
        val anchorElapsedMs = 5_000_000L
        val playing = VisteonMediaState(
            hasNotificationAccess = true,
            isSessionActive = true,
            playbackState = MediaPlaybackState.PLAYING,
            positionMs = 30_000L,
            durationMs = 120_000L,
            playbackSpeed = 1.0f,
            positionTimestampMs = anchorElapsedMs
        )

        // 1. Advancing monotonic clock extrapolates linearly while PLAYING
        assertEquals(30_000L, playing.computeCurrentPositionMs(anchorElapsedMs))
        assertEquals(35_000L, playing.computeCurrentPositionMs(anchorElapsedMs + 5_000L))

        // 2. Playback speed (1.5x) scales elapsed time accurately
        val fastPlaying = playing.copy(playbackSpeed = 1.5f)
        assertEquals(45_000L, fastPlaying.computeCurrentPositionMs(anchorElapsedMs + 10_000L))

        // 3. PAUSED and BUFFERING freeze progress regardless of elapsed monotonic time
        val paused = playing.copy(
            playbackState = MediaPlaybackState.PAUSED,
            positionMs = 42_000L,
            positionTimestampMs = anchorElapsedMs + 12_000L
        )
        assertEquals(42_000L, paused.computeCurrentPositionMs(anchorElapsedMs + 60_000L))

        val buffering = paused.copy(playbackState = MediaPlaybackState.BUFFERING)
        assertEquals(42_000L, buffering.computeCurrentPositionMs(anchorElapsedMs + 60_000L))

        // 4. Resuming from pause continues from resumed anchor cleanly
        val resumed = paused.copy(
            playbackState = MediaPlaybackState.PLAYING,
            positionMs = 42_000L,
            positionTimestampMs = anchorElapsedMs + 70_000L
        )
        assertEquals(46_000L, resumed.computeCurrentPositionMs(anchorElapsedMs + 74_000L))

        // 5. Seeking updates anchor immediately without stale drift
        val seeked = resumed.copy(
            positionMs = 90_000L,
            positionTimestampMs = anchorElapsedMs + 75_000L
        )
        assertEquals(92_000L, seeked.computeCurrentPositionMs(anchorElapsedMs + 77_000L))

        // 6. Clamps cleanly within [0, durationMs] when duration is known
        assertEquals(120_000L, seeked.computeCurrentPositionMs(anchorElapsedMs + 200_000L))

        // 7. Inactive session clears stale progress to 0 ms
        val cleared = VisteonMediaState.unavailable(hasPermission = true)
        assertEquals(0L, cleared.computeCurrentPositionMs(anchorElapsedMs + 200_000L))
    }

    @Test
    fun `pending seek reconciliation prevents pre-seek jump and times out safely if unsupported`() {
        val seekIssuedAt = 6_000_000L
        val pending = PendingSeekState(
            targetPositionMs = 90_000L,
            issuedAtElapsedMs = seekIssuedAt,
            tokenId = "tok-1",
            trackKey = "com.spotify.music|Track|Album"
        )

        // 1. Stale controller snapshot 300ms later still at old 20_000ms must NOT overwrite pending seek 90_000ms
        val staleHeld = VisteonMediaState.reconcilePlaybackAnchor(
            pending = pending,
            reportedPosMs = 20_300L,
            reportedAnchorElapsedMs = seekIssuedAt + 300L,
            mappedState = MediaPlaybackState.PLAYING,
            currentTokenId = "tok-1",
            currentTrackKey = "com.spotify.music|Track|Album",
            nowElapsedRealtimeMs = seekIssuedAt + 300L
        )
        assertTrue(staleHeld.keepPendingSeek)
        assertEquals(90_000L, staleHeld.positionMs)
        assertEquals(seekIssuedAt, staleHeld.positionTimestampMs)

        // 2. Player confirms position near 90_000ms -> clear pending seek and adopt real anchor
        val confirmed = VisteonMediaState.reconcilePlaybackAnchor(
            pending = pending,
            reportedPosMs = 90_400L,
            reportedAnchorElapsedMs = seekIssuedAt + 450L,
            mappedState = MediaPlaybackState.PLAYING,
            currentTokenId = "tok-1",
            currentTrackKey = "com.spotify.music|Track|Album",
            nowElapsedRealtimeMs = seekIssuedAt + 450L
        )
        assertFalse(confirmed.keepPendingSeek)
        assertEquals(90_400L, confirmed.positionMs)

        // 3. Timeout exceeded (rejected / unsupported seek) -> snap back cleanly to true player position
        val timedOut = VisteonMediaState.reconcilePlaybackAnchor(
            pending = pending,
            reportedPosMs = 22_600L,
            reportedAnchorElapsedMs = seekIssuedAt + 2600L,
            mappedState = MediaPlaybackState.PLAYING,
            currentTokenId = "tok-1",
            currentTrackKey = "com.spotify.music|Track|Album",
            nowElapsedRealtimeMs = seekIssuedAt + 2600L
        )
        assertFalse(timedOut.keepPendingSeek)
        assertEquals(22_600L, timedOut.positionMs)

        // 4. Track change immediately clears pending seek even before timeout
        val trackChanged = VisteonMediaState.reconcilePlaybackAnchor(
            pending = pending,
            reportedPosMs = 1_000L,
            reportedAnchorElapsedMs = seekIssuedAt + 200L,
            mappedState = MediaPlaybackState.PLAYING,
            currentTokenId = "tok-1",
            currentTrackKey = "com.spotify.music|Next Track|Album",
            nowElapsedRealtimeMs = seekIssuedAt + 200L
        )
        assertFalse(trackChanged.keepPendingSeek)
        assertEquals(1_000L, trackChanged.positionMs)
    }
}
