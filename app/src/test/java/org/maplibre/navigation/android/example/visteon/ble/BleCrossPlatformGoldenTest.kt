package org.maplibre.navigation.android.example.visteon.ble

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Consumes the canonical shared `ble_golden_vectors.json` fixture (verified byte-for-byte
 * against the sibling cockpit-display repo when present) so Python and Kotlin test identical vectors.
 */
class BleCrossPlatformGoldenTest {

    private fun loadCanonicalGoldenJson(): String {
        val resourceText = javaClass.classLoader
            ?.getResourceAsStream("ble_golden_vectors.json")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Missing test resource ble_golden_vectors.json")

        // Consistency check against canonical sibling repo fixture when present on disk
        val candidates = listOf(
            File("../visteon-cockpit-display/shared/protocol/ble_golden_vectors.json"),
            File("../../visteon-cockpit-display/shared/protocol/ble_golden_vectors.json")
        )
        for (candidate in candidates) {
            if (candidate.isFile) {
                val canonical = candidate.readText(Charsets.UTF_8)
                assertEquals(
                    "Android test resource ble_golden_vectors.json is out of sync with ${candidate.path}",
                    canonical.replace("\r\n", "\n"),
                    resourceText.replace("\r\n", "\n")
                )
            }
        }
        return resourceText
    }

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun `matches canonical golden UUIDs, MTU cases, single and multi-chunk frames, out-of-order, and invalid headers`() {
        val root = Json.parseToJsonElement(loadCanonicalGoldenJson()).jsonObject

        val uuids = root["uuids"]!!.jsonObject
        assertEquals(uuids["service"]!!.jsonPrimitive.content, VisteonBleConstants.SERVICE_UUID.toString())
        assertEquals(uuids["telemetry_write"]!!.jsonPrimitive.content, VisteonBleConstants.CHAR_TELEMETRY_WRITE_UUID.toString())
        assertEquals(uuids["command_notify"]!!.jsonPrimitive.content, VisteonBleConstants.CHAR_COMMAND_NOTIFY_UUID.toString())
        assertEquals(uuids["command_result_write"]!!.jsonPrimitive.content, VisteonBleConstants.CHAR_COMMAND_RESULT_WRITE_UUID.toString())
        assertEquals(uuids["device_info_read"]!!.jsonPrimitive.content, VisteonBleConstants.CHAR_DEVICE_INFO_READ_UUID.toString())
        assertEquals(uuids["cccd"]!!.jsonPrimitive.content, VisteonBleConstants.CCCD_UUID.toString())

        for (elem in root["mtu_att_payload_cases"]!!.jsonArray) {
            val obj = elem.jsonObject
            val mtu = obj["mtu"]!!.jsonPrimitive.int
            val expected = obj["expected_att_payload"]!!.jsonPrimitive.int
            assertEquals(expected, BlePacketFramer.computeAttPayloadSize(mtu))
        }

        for (elem in root["golden_frames"]!!.jsonArray) {
            val frame = elem.jsonObject
            val msgId = frame["message_id"]!!.jsonPrimitive.int
            val attPayload = frame["att_payload_size"]!!.jsonPrimitive.int
            val raw = frame["json"]!!.jsonPrimitive.content.encodeToByteArray()

            val pkts = BlePacketFramer.fragment(msgId, raw, attPayloadSize = attPayload)
            frame["expected_packets_hex"]?.jsonArray?.let { expectedArr ->
                assertEquals(expectedArr.map { it.jsonPrimitive.content }, pkts.map { bytesToHex(it) })
            }
            frame["expected_chunk_count"]?.jsonPrimitive?.int?.let { expectedCount ->
                assertEquals(expectedCount, pkts.size)
            }

            // Reverse out-of-order reassembly
            val rxRev = BlePacketReassembler()
            var revOut: ByteArray? = null
            for (pkt in pkts.reversed()) {
                val res = rxRev.onPacketReceived(pkt)
                if (res is BlePacketReassembler.ReassemblyResult.Complete) {
                    revOut = res.payload
                }
            }
            assertArrayEquals(raw, revOut)

            // Arbitrary permutation out-of-order reassembly
            frame["out_of_order_indices"]?.jsonArray?.let { permArr ->
                val rxPerm = BlePacketReassembler()
                var permOut: ByteArray? = null
                for (idxElem in permArr) {
                    val res = rxPerm.onPacketReceived(pkts[idxElem.jsonPrimitive.int])
                    if (res is BlePacketReassembler.ReassemblyResult.Complete) {
                        permOut = res.payload
                    }
                }
                assertArrayEquals(raw, permOut)
            }
        }

        val rxErr = BlePacketReassembler()
        for (badElem in root["invalid_packets_hex"]!!.jsonArray) {
            val bad = badElem.jsonObject
            val res = rxErr.onPacketReceived(hexToBytes(bad["hex"]!!.jsonPrimitive.content))
            assertTrue(
                "Expected Rejected for ${bad["name"]!!.jsonPrimitive.content}",
                res is BlePacketReassembler.ReassemblyResult.Rejected
            )
        }
    }

    @Test
    fun `matches canonical duplicate, conflicting, interleaved rollover, max boundary, and expiration cases`() {
        val root = Json.parseToJsonElement(loadCanonicalGoldenJson()).jsonObject

        // Duplicate & conflicting
        val dupCases = root["duplicate_and_conflicting_cases"]!!.jsonObject
        val rxDup = BlePacketReassembler()
        val dupInflight = dupCases["duplicate_inflight_chunk"]!!.jsonObject
        assertTrue(rxDup.onPacketReceived(hexToBytes(dupInflight["packet0_hex"]!!.jsonPrimitive.content)) is BlePacketReassembler.ReassemblyResult.Pending)
        assertTrue(rxDup.onPacketReceived(hexToBytes(dupInflight["packet0_duplicate_hex"]!!.jsonPrimitive.content)) is BlePacketReassembler.ReassemblyResult.Rejected)

        val dupCompleted = dupCases["duplicate_completed_message"]!!.jsonObject
        val compPkt = hexToBytes(dupCompleted["packet_hex"]!!.jsonPrimitive.content)
        assertTrue(rxDup.onPacketReceived(compPkt) is BlePacketReassembler.ReassemblyResult.Complete)
        assertTrue(rxDup.onPacketReceived(compPkt) is BlePacketReassembler.ReassemblyResult.Rejected)

        val conflict = dupCases["conflicting_chunk_count"]!!.jsonObject
        assertTrue(rxDup.onPacketReceived(hexToBytes(conflict["packet0_hex"]!!.jsonPrimitive.content)) is BlePacketReassembler.ReassemblyResult.Pending)
        assertTrue(rxDup.onPacketReceived(hexToBytes(conflict["packet1_conflict_hex"]!!.jsonPrimitive.content)) is BlePacketReassembler.ReassemblyResult.Rejected)

        // Interleaved & rollover
        val inter = root["interleaved_and_rollover_messages"]!!.jsonObject
        val interAtt = inter["att_payload_size"]!!.jsonPrimitive.int
        val msgs = inter["messages"]!!.jsonArray.map {
            val m = it.jsonObject
            m["message_id"]!!.jsonPrimitive.int to m["json"]!!.jsonPrimitive.content.encodeToByteArray()
        }
        val chunked = msgs.map { (mid, body) -> BlePacketFramer.fragment(mid, body, attPayloadSize = interAtt) }
        val maxLen = chunked.maxOf { it.size }
        val rxInter = BlePacketReassembler()
        val completed = mutableMapOf<Int, ByteArray>()
        for (idx in 0 until maxLen) {
            for (i in msgs.indices) {
                if (idx < chunked[i].size) {
                    val res = rxInter.onPacketReceived(chunked[i][idx])
                    if (res is BlePacketReassembler.ReassemblyResult.Complete) {
                        completed[msgs[i].first] = res.payload
                    }
                }
            }
        }
        assertEquals(msgs.size, completed.size)
        for ((mid, body) in msgs) {
            assertArrayEquals(body, completed[mid])
        }

        // Max message boundary
        val bnd = root["max_message_boundary"]!!.jsonObject
        val maxBytes = bnd["max_message_bytes"]!!.jsonPrimitive.int
        val bndAtt = bnd["att_payload_size"]!!.jsonPrimitive.int
        val expectedMaxChunks = bnd["expected_chunks_for_max_at_mtu23"]!!.jsonPrimitive.int
        assertEquals(VisteonBleConstants.MAX_MESSAGE_BYTES, maxBytes)
        val maxPayload = ByteArray(maxBytes) { 'x'.code.toByte() }
        val maxPkts = BlePacketFramer.fragment(200, maxPayload, attPayloadSize = bndAtt)
        assertEquals(expectedMaxChunks, maxPkts.size)
        val rxMax = BlePacketReassembler()
        var maxOut: ByteArray? = null
        for (p in maxPkts) {
            val res = rxMax.onPacketReceived(p)
            if (res is BlePacketReassembler.ReassemblyResult.Complete) {
                maxOut = res.payload
            }
        }
        assertArrayEquals(maxPayload, maxOut)

        var threwOverMax = false
        try {
            BlePacketFramer.fragment(201, ByteArray(maxBytes + 1) { 'x'.code.toByte() }, attPayloadSize = bndAtt)
        } catch (_: IllegalArgumentException) {
            threwOverMax = true
        }
        assertTrue("Expected fragment() to reject > MAX_MESSAGE_BYTES", threwOverMax)

        // Reassembly expiration
        val exp = root["reassembly_expiration"]!!.jsonObject
        assertEquals(VisteonBleConstants.REASSEMBLY_TIMEOUT_MS, exp["timeout_ms"]!!.jsonPrimitive.long)
        var nowMs = exp["t0_ms"]!!.jsonPrimitive.long
        val rxExp = BlePacketReassembler(clockMs = { nowMs })
        assertTrue(rxExp.onPacketReceived(hexToBytes(exp["chunk0_hex"]!!.jsonPrimitive.content)) is BlePacketReassembler.ReassemblyResult.Pending)
        nowMs = exp["t_expired_ms"]!!.jsonPrimitive.long
        assertTrue(rxExp.onPacketReceived(hexToBytes(exp["chunk1_hex"]!!.jsonPrimitive.content)) is BlePacketReassembler.ReassemblyResult.Pending)
        nowMs = exp["t_expired_ms"]!!.jsonPrimitive.long + exp["timeout_ms"]!!.jsonPrimitive.long + 1
        assertTrue(rxExp.onPacketReceived(hexToBytes(exp["fresh_complete_hex"]!!.jsonPrimitive.content)) is BlePacketReassembler.ReassemblyResult.Complete)
    }
}
