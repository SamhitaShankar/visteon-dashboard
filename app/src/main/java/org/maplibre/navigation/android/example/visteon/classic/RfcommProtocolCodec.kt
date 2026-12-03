package org.maplibre.navigation.android.example.visteon.classic

import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleNavEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.NavigationCommandHandler
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState

/**
 * Wire-level 4-byte big-endian uint32 length-prefixed framing for Bluetooth Classic RFCOMM.
 * No BLE MTU fragmentation is applied over RFCOMM byte streams.
 */
object RfcommFrameCodec {

    fun encodeFrame(payload: ByteArray): ByteArray {
        val len = payload.size
        require(len in 1..VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES) {
            "RFCOMM payload size $len out of bounds (1..${VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES})"
        }
        val frame = ByteArray(VisteonClassicConstants.LENGTH_PREFIX_BYTES + len)
        frame[0] = ((len ushr 24) and 0xFF).toByte()
        frame[1] = ((len ushr 16) and 0xFF).toByte()
        frame[2] = ((len ushr 8) and 0xFF).toByte()
        frame[3] = (len and 0xFF).toByte()
        payload.copyInto(frame, destinationOffset = VisteonClassicConstants.LENGTH_PREFIX_BYTES)
        return frame
    }
}

/**
 * Stateful byte-stream decoder supporting partial reads, multiple frames in one read,
 * and strict invalid-length / buffer bounds enforcement.
 */
class RfcommFrameDecoder(
    private val maxPayloadBytes: Int = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
) {
    data class DecodeResult(
        val frames: List<ByteArray>,
        val errors: List<String>,
        val fatalStreamError: Boolean = false
    )

    private var buffer = ByteArray(1024)
    private var bufferedLength = 0

    @Synchronized
    fun feed(chunk: ByteArray, length: Int = chunk.size): DecodeResult {
        if (length <= 0) {
            return DecodeResult(emptyList(), emptyList(), fatalStreamError = false)
        }
        require(length <= chunk.size) { "Chunk length $length > array size ${chunk.size}" }

        val maxBufferCap = maxPayloadBytes + VisteonClassicConstants.LENGTH_PREFIX_BYTES * 4
        if (bufferedLength + length > maxBufferCap && bufferedLength == 0 && length > maxBufferCap) {
            // Single massive read can still contain multiple small frames; allow temporary growth up to chunk size
            ensureCapacity(length)
        } else {
            ensureCapacity(bufferedLength + length)
        }

        chunk.copyInto(buffer, destinationOffset = bufferedLength, startIndex = 0, endIndex = length)
        bufferedLength += length

        val frames = mutableListOf<ByteArray>()
        val errors = mutableListOf<String>()
        var offset = 0

        while (bufferedLength - offset >= VisteonClassicConstants.LENGTH_PREFIX_BYTES) {
            val payloadLenLong = ((buffer[offset].toLong() and 0xFF) shl 24) or
                ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
                ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
                (buffer[offset + 3].toLong() and 0xFF)

            if (payloadLenLong <= 0L || payloadLenLong > maxPayloadBytes.toLong()) {
                errors.add("Invalid RFCOMM frame length=$payloadLenLong (max=$maxPayloadBytes)")
                reset()
                return DecodeResult(frames, errors, fatalStreamError = true)
            }

            val payloadLen = payloadLenLong.toInt()
            val totalFrameSize = VisteonClassicConstants.LENGTH_PREFIX_BYTES + payloadLen
            if (bufferedLength - offset < totalFrameSize) {
                // Wait cleanly for remaining bytes in next InputStream read
                break
            }

            val payload = buffer.copyOfRange(
                offset + VisteonClassicConstants.LENGTH_PREFIX_BYTES,
                offset + totalFrameSize
            )
            frames.add(payload)
            offset += totalFrameSize
        }

        // Compact remaining partial tail
        if (offset > 0) {
            val remaining = bufferedLength - offset
            if (remaining > 0) {
                buffer.copyInto(buffer, destinationOffset = 0, startIndex = offset, endIndex = bufferedLength)
            }
            bufferedLength = remaining
        }

        return DecodeResult(frames, errors, fatalStreamError = false)
    }

    @Synchronized
    fun hasIncompleteFrame(): Boolean = bufferedLength > 0

    @Synchronized
    fun bufferedByteCount(): Int = bufferedLength

    @Synchronized
    fun reset() {
        bufferedLength = 0
    }

    private fun ensureCapacity(required: Int) {
        if (buffer.size >= required) return
        var newCap = buffer.size * 2
        while (newCap < required) {
            newCap *= 2
        }
        buffer = buffer.copyOf(newCap)
    }
}

/**
 * Bounded single-writer queue for RFCOMM frames:
 * - CONTROL (command ACKs) jump ahead of queued TELEMETRY frames.
 * - Newer TELEMETRY updates coalesce queued TELEMETRY frames safely without EVER
 *   discarding or corrupting a frame already popped and being written to OutputStream.
 */
class RfcommWriteQueue(
    private val maxQueueSize: Int = VisteonClassicConstants.MAX_WRITE_QUEUE_SIZE
) {
    enum class Priority {
        CONTROL,      // Highest: command acknowledgements
        TELEMETRY,    // High: navigation state updates (coalesces older queued TELEMETRY)
        NOTIFICATION, // High-normal: call alerts & message notifications
        MEDIA,        // Medium: media state updates (coalesces older queued MEDIA)
        ROUTE,        // Bulk-priority: chunked route polyline frames (preempts ARTWORK without blocking nav/calls)
        ARTWORK       // Lowest: chunked album artwork frames
    }

    data class FrameWriteItem(
        val id: Int,
        val priority: Priority,
        val frameBytes: ByteArray,
        val onComplete: (Boolean) -> Unit = {},
        val coalesceKey: String? = null
    )

    private val queue = ArrayDeque<FrameWriteItem>()
    private var inFlightItem: FrameWriteItem? = null
    private var droppedStaleTelemetryCount: Long = 0L

    @Synchronized
    fun enqueue(
        id: Int,
        priority: Priority,
        frameBytes: ByteArray,
        onComplete: (Boolean) -> Unit = {},
        coalesceKey: String? = null
    ): Boolean {
        if (priority == Priority.TELEMETRY || priority == Priority.MEDIA) {
            // Coalesce pending unstarted frames sharing the same priority + stream key, never touching inFlightItem
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val existing = iterator.next()
                val keyMatches = coalesceKey == null || existing.coalesceKey == null || existing.coalesceKey == coalesceKey
                if (existing.priority == priority && keyMatches) {
                    iterator.remove()
                    existing.onComplete(false)
                    if (priority == Priority.TELEMETRY) {
                        droppedStaleTelemetryCount++
                    }
                }
            }
        }

        while (queue.size >= maxQueueSize) {
            if (!shedLowestPriorityLocked(priority)) {
                return false
            }
        }

        val item = FrameWriteItem(id, priority, frameBytes, onComplete, coalesceKey)
        val list = queue.toMutableList()
        var insertIdx = list.size
        if (priority != Priority.ARTWORK) {
            insertIdx = 0
            while (insertIdx < list.size && list[insertIdx].priority.ordinal <= priority.ordinal) {
                insertIdx++
            }
        }
        list.add(insertIdx, item)
        queue.clear()
        queue.addAll(list)
        return true
    }

    @Synchronized
    fun takeNextToWrite(): FrameWriteItem? {
        if (inFlightItem != null || queue.isEmpty()) return null
        val next = queue.removeFirst()
        inFlightItem = next
        return next
    }

    @Synchronized
    fun finishInFlight(success: Boolean = true) {
        val finished = inFlightItem
        inFlightItem = null
        finished?.onComplete?.invoke(success)
    }

    @Synchronized
    fun clear(): List<FrameWriteItem> {
        val pending = queue.toList()
        queue.clear()
        val active = inFlightItem
        inFlightItem = null
        active?.onComplete?.invoke(false)
        pending.forEach { it.onComplete(false) }
        return pending
    }

    @Synchronized
    fun depth(): Int = queue.size + if (inFlightItem != null) 1 else 0

    @Synchronized
    fun droppedTelemetryCount(): Long = droppedStaleTelemetryCount

    private fun shedLowestPriorityLocked(incomingPriority: Priority): Boolean {
        // Prefer shedding ARTWORK, then ROUTE, then MEDIA, then NOTIFICATION, then TELEMETRY
        val order = listOf(Priority.ARTWORK, Priority.ROUTE, Priority.MEDIA, Priority.NOTIFICATION, Priority.TELEMETRY)
        for (p in order) {
            if (p.ordinal < incomingPriority.ordinal && p != Priority.ARTWORK) continue
            val it = queue.iterator()
            while (it.hasNext()) {
                val candidate = it.next()
                if (candidate.priority == p) {
                    it.remove()
                    candidate.onComplete(false)
                    if (p == Priority.TELEMETRY) {
                        droppedStaleTelemetryCount++
                    }
                    return true
                }
            }
        }
        return false
    }
}

data class RfcommVerificationReport(
    val completeFramePassed: Boolean,
    val partialReadPassed: Boolean,
    val multiFramePassed: Boolean,
    val utf8RoadDestPassed: Boolean,
    val invalidLengthRejectedPassed: Boolean,
    val queueIntegrityPassed: Boolean,
    val commandRoundTripPassed: Boolean,
    val payloadBytes: Int,
    val framedBytes: Int,
    val failureDetail: String? = null
) {
    val overallPassed: Boolean
        get() = completeFramePassed &&
            partialReadPassed &&
            multiFramePassed &&
            utf8RoadDestPassed &&
            invalidLengthRejectedPassed &&
            queueIntegrityPassed &&
            commandRoundTripPassed
}

object RfcommProtocolVerificationRunner {

    fun runSelfTest(currentState: VisteonNavigationState, messageId: Int): RfcommVerificationReport {
        return try {
            val navBytes = BleProtocolCodec.encodeNavStateEnvelope(
                messageId = messageId,
                state = currentState,
                maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
            )
            val framed = RfcommFrameCodec.encodeFrame(navBytes)

            // 1. Complete frame decode
            val d1 = RfcommFrameDecoder()
            val r1 = d1.feed(framed)
            val completeOk = r1.errors.isEmpty() &&
                r1.frames.size == 1 &&
                r1.frames[0].contentEquals(navBytes) &&
                BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(r1.frames[0].decodeToString()).messageId == messageId

            // 2. Partial reads (3-byte chunks splitting length header & JSON body)
            val d2 = RfcommFrameDecoder()
            val partialFrames = mutableListOf<ByteArray>()
            var pos = 0
            while (pos < framed.size) {
                val end = minOf(pos + 3, framed.size)
                val step = d2.feed(framed.copyOfRange(pos, end))
                partialFrames.addAll(step.frames)
                pos = end
            }
            val partialOk = partialFrames.size == 1 && partialFrames[0].contentEquals(navBytes) && !d2.hasIncompleteFrame()

            // 3. Multiple consecutive frames + UTF-8 non-ASCII street/destination
            val utf8State = currentState.copy(
                isNavigating = true,
                destinationName = "Café École №42 — Anna Salai",
                upcomingStreetName = "Straße des 17. Juni"
            )
            val utf8Bytes = BleProtocolCodec.encodeNavStateEnvelope(
                messageId + 1,
                utf8State,
                maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
            )
            val fUtf8 = RfcommFrameCodec.encodeFrame(utf8Bytes)
            val combined = framed + fUtf8
            val d3 = RfcommFrameDecoder()
            val r3 = d3.feed(combined)
            val multiOk = r3.errors.isEmpty() && r3.frames.size == 2 && r3.frames[1].contentEquals(utf8Bytes)
            val decodedUtf8 = if (multiOk) {
                BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(r3.frames[1].decodeToString())
            } else null
            val utf8Ok = decodedUtf8?.payload?.destinationName == utf8State.destinationName &&
                decodedUtf8?.payload?.currentStreetName == utf8State.upcomingStreetName

            // 4. Invalid length rejection (0 and oversized)
            val d4 = RfcommFrameDecoder()
            val badLenRes = d4.feed(byteArrayOf(0x00, 0x00, 0x40, 0x00, '{'.code.toByte()))
            val invalidLenOk = badLenRes.fatalStreamError && badLenRes.errors.isNotEmpty()

            // 5. Queue complete-frame integrity & ACK priority
            val q = RfcommWriteQueue(maxQueueSize = 8)
            q.enqueue(1, RfcommWriteQueue.Priority.TELEMETRY, framed)
            val inFlight = q.takeNextToWrite()
            q.enqueue(2, RfcommWriteQueue.Priority.TELEMETRY, fUtf8)
            q.enqueue(3, RfcommWriteQueue.Priority.CONTROL, RfcommFrameCodec.encodeFrame("{\"ack\":1}".encodeToByteArray()))
            q.finishInFlight()
            val nextPop = q.takeNextToWrite()
            q.finishInFlight()
            val queueOk = inFlight?.id == 1 && nextPop?.priority == RfcommWriteQueue.Priority.CONTROL && inFlight.frameBytes.contentEquals(framed)

            // 6. Command round trip over RFCOMM frame codec
            val localDispatcher = BleCommandDispatcher(object : NavigationCommandHandler {
                override fun currentNavigationState() = currentState
                override fun setMuted(muted: Boolean) = NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "No-op")
                override fun stopNavigation() = NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "No-op")
            })
            val cmdFrame = RfcommFrameCodec.encodeFrame(BleProtocolCodec.encodeCommandEnvelope(77, BleCommandName.PING))
            val d5 = RfcommFrameDecoder()
            val cmdDecoded = d5.feed(cmdFrame).frames.firstOrNull()
            val ack = cmdDecoded?.let { localDispatcher.dispatch(it, isAuthorizedSource = true) }
            val cmdOk = ack?.ok == true && ack.code == BleStatusCode.OK && ack.requestId == 77

            RfcommVerificationReport(
                completeFramePassed = completeOk,
                partialReadPassed = partialOk,
                multiFramePassed = multiOk,
                utf8RoadDestPassed = utf8Ok,
                invalidLengthRejectedPassed = invalidLenOk,
                queueIntegrityPassed = queueOk,
                commandRoundTripPassed = cmdOk,
                payloadBytes = navBytes.size,
                framedBytes = framed.size
            )
        } catch (t: Throwable) {
            RfcommVerificationReport(
                completeFramePassed = false,
                partialReadPassed = false,
                multiFramePassed = false,
                utf8RoadDestPassed = false,
                invalidLengthRejectedPassed = false,
                queueIntegrityPassed = false,
                commandRoundTripPassed = false,
                payloadBytes = 0,
                framedBytes = 0,
                failureDetail = t.message
            )
        }
    }
}
