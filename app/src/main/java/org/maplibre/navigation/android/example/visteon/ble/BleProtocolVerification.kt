package org.maplibre.navigation.android.example.visteon.ble

import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState

/**
 * Structured result for one local loopback protocol verification pass at a specific MTU.
 * Every flag reflects real runtime execution (encoding, chunking, reassembly, byte compare, decode).
 */
data class BleMtuVerificationResult(
    val messageType: String,
    val testMtu: Int,
    val attPayloadCapacityBytes: Int,
    val frameHeaderBytes: Int,
    val originalJsonBytes: Int,
    val fragmentsGenerated: Int,
    val fragmentsReassembled: Int,
    val reassembledBytes: Int,
    val exactByteEquality: Boolean,
    val encodingPassed: Boolean,
    val fragmentationPassed: Boolean,
    val reassemblyPassed: Boolean,
    val decodingPassed: Boolean,
    val failureReason: String? = null
) {
    val overallPassed: Boolean
        get() = encodingPassed &&
            fragmentationPassed &&
            reassemblyPassed &&
            decodingPassed &&
            exactByteEquality
}

data class BleDualMtuVerificationReport(
    val navMtu23: BleMtuVerificationResult,
    val navMtu247: BleMtuVerificationResult,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val overallPassed: Boolean
        get() = navMtu23.overallPassed && navMtu247.overallPassed
}

/**
 * Executes real protocol verification using [BleProtocolCodec], [BlePacketFramer],
 * and [BlePacketReassembler] over genuine [VisteonNavigationState] snapshots without
 * physical BLE RF hardware.
 */
object BleProtocolVerificationRunner {

    fun verifyNavStateAtMtu(
        state: VisteonNavigationState,
        messageId: Int,
        testMtu: Int
    ): BleMtuVerificationResult {
        val attCapacity = BlePacketFramer.computeAttPayloadSize(testMtu)
        val headerSize = VisteonBleConstants.FRAME_HEADER_BYTES

        val originalBytes: ByteArray = try {
            BleProtocolCodec.encodeNavStateEnvelope(messageId, state)
        } catch (t: Throwable) {
            return BleMtuVerificationResult(
                messageType = BleMessageType.NAV_STATE,
                testMtu = testMtu,
                attPayloadCapacityBytes = attCapacity,
                frameHeaderBytes = headerSize,
                originalJsonBytes = 0,
                fragmentsGenerated = 0,
                fragmentsReassembled = 0,
                reassembledBytes = 0,
                exactByteEquality = false,
                encodingPassed = false,
                fragmentationPassed = false,
                reassemblyPassed = false,
                decodingPassed = false,
                failureReason = "Encode error: ${t.message}"
            )
        }

        val packets: List<ByteArray> = try {
            BlePacketFramer.fragment(messageId, originalBytes, attCapacity)
        } catch (t: Throwable) {
            return BleMtuVerificationResult(
                messageType = BleMessageType.NAV_STATE,
                testMtu = testMtu,
                attPayloadCapacityBytes = attCapacity,
                frameHeaderBytes = headerSize,
                originalJsonBytes = originalBytes.size,
                fragmentsGenerated = 0,
                fragmentsReassembled = 0,
                reassembledBytes = 0,
                exactByteEquality = false,
                encodingPassed = true,
                fragmentationPassed = false,
                reassemblyPassed = false,
                decodingPassed = false,
                failureReason = "Fragmentation error: ${t.message}"
            )
        }

        val fragmentationPassed = packets.isNotEmpty() && packets.all { it.size in (headerSize + 1)..attCapacity }

        val reassembler = BlePacketReassembler()
        var reassembledCount = 0
        var reassembledBytes: ByteArray? = null
        var failureReason: String? = null

        for (pkt in packets) {
            when (val res = reassembler.onPacketReceived(pkt)) {
                is BlePacketReassembler.ReassemblyResult.Pending -> {
                    reassembledCount++
                }
                is BlePacketReassembler.ReassemblyResult.Complete -> {
                    reassembledCount++
                    reassembledBytes = res.payload
                }
                is BlePacketReassembler.ReassemblyResult.Rejected -> {
                    failureReason = "Reassembly rejected: ${res.reason}"
                    break
                }
            }
        }

        val reassemblyPassed = reassembledBytes != null && reassembledCount == packets.size && failureReason == null
        val exactByteEquality = reassembledBytes?.contentEquals(originalBytes) == true

        val decodingPassed = if (reassembledBytes != null) {
            try {
                val header = BleProtocolCodec.decodeHeader(reassembledBytes).getOrThrow()
                val decoded = BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(reassembledBytes.decodeToString())
                header.type == BleMessageType.NAV_STATE &&
                    decoded.messageId == messageId &&
                    decoded.payload.isNavigating == state.isNavigating &&
                    decoded.payload.isSimulated == state.isSimulated
            } catch (t: Throwable) {
                failureReason = failureReason ?: "Decode error: ${t.message}"
                false
            }
        } else {
            false
        }

        return BleMtuVerificationResult(
            messageType = BleMessageType.NAV_STATE,
            testMtu = testMtu,
            attPayloadCapacityBytes = attCapacity,
            frameHeaderBytes = headerSize,
            originalJsonBytes = originalBytes.size,
            fragmentsGenerated = packets.size,
            fragmentsReassembled = reassembledCount,
            reassembledBytes = reassembledBytes?.size ?: 0,
            exactByteEquality = exactByteEquality,
            encodingPassed = true,
            fragmentationPassed = fragmentationPassed,
            reassemblyPassed = reassemblyPassed,
            decodingPassed = decodingPassed,
            failureReason = failureReason
        )
    }

    fun runDualMtuNavVerification(
        state: VisteonNavigationState,
        baseMessageId: Int
    ): BleDualMtuVerificationReport {
        val id23 = baseMessageId.coerceIn(1, 0xFFFE)
        val id247 = if (id23 >= 0xFFFE) 1 else id23 + 1
        return BleDualMtuVerificationReport(
            navMtu23 = verifyNavStateAtMtu(state, id23, VisteonBleConstants.DEFAULT_MTU),
            navMtu247 = verifyNavStateAtMtu(state, id247, VisteonBleConstants.TARGET_MTU)
        )
    }
}
