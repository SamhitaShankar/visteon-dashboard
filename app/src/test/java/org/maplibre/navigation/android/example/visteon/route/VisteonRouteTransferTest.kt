package org.maplibre.navigation.android.example.visteon.route

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleGattOperationQueue
import org.maplibre.navigation.android.example.visteon.ble.BleNavEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BlePacketFramer
import org.maplibre.navigation.android.example.visteon.ble.BlePacketReassembler
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.BleRouteChunkEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteChunkPayload
import org.maplibre.navigation.android.example.visteon.ble.BleRouteClearEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteEndEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteEndPayload
import org.maplibre.navigation.android.example.visteon.ble.BleRouteMetaEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteMetaPayload
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.NavigationCommandHandler
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameCodec
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameDecoder
import org.maplibre.navigation.android.example.visteon.classic.RfcommWriteQueue
import org.maplibre.navigation.android.example.visteon.classic.VisteonClassicConstants
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.navigation.core.models.RouteOptions
import org.maplibre.navigation.core.models.UnitType
import org.maplibre.spatialk.geojson.Position

class VisteonRouteTransferTest {

    private fun buildSampleDirectionsRoute(
        polyline: String,
        distance: Double = 15_420.0,
        duration: Double = 1_120.0
    ): DirectionsRoute {
        return DirectionsRoute(
            geometry = polyline,
            legs = emptyList(),
            distance = distance,
            duration = duration,
            routeOptions = RouteOptions(
                baseUrl = "https://valhalla.routing",
                profile = "valhalla",
                user = "valhalla",
                accessToken = "valhalla",
                voiceUnits = UnitType.METRIC,
                coordinates = listOf(
                    Position(longitude = 77.594563, latitude = 12.971599),
                    Position(longitude = 80.270718, latitude = 13.082680)
                ),
                requestUuid = "req-1"
            )
        )
    }

    private fun roundTripRouteThroughTransport(
        snapshot: PreparedRouteSnapshot,
        rawChunkBytes: Int,
        maxMessageBytes: Int,
        bleMtu: Int? = null
    ): RouteTransferReassembler.Result {
        val chunks = VisteonRouteProcessor.chunkRouteBytes(snapshot.utf8Bytes, rawChunkBytes)
        val meta = BleRouteMetaPayload(
            sessionId = snapshot.sessionId,
            routeId = snapshot.routeId,
            revision = snapshot.revision,
            encoding = snapshot.encoding,
            precision = snapshot.precision,
            totalBytes = snapshot.totalBytes,
            totalChunks = chunks.size,
            maxChunkBytes = rawChunkBytes,
            sha256Full = snapshot.sha256Full,
            totalDistanceMeters = snapshot.totalDistanceMeters,
            totalDurationSeconds = snapshot.totalDurationSeconds,
            originLatitude = snapshot.originLatitude,
            originLongitude = snapshot.originLongitude,
            destinationLatitude = snapshot.destinationLatitude,
            destinationLongitude = snapshot.destinationLongitude,
            destinationName = snapshot.destinationName,
            isSimulated = snapshot.isSimulated,
            timestampMs = snapshot.timestampMs
        )
        val frames = buildList {
            add(BleProtocolCodec.encodeRouteMetaEnvelope(1, meta, maxMessageBytes))
            chunks.forEachIndexed { idx, b64 ->
                add(
                    BleProtocolCodec.encodeRouteChunkEnvelope(
                        2 + idx,
                        BleRouteChunkPayload(
                            sessionId = snapshot.sessionId,
                            routeId = snapshot.routeId,
                            revision = snapshot.revision,
                            sequence = idx,
                            totalChunks = chunks.size,
                            dataBase64 = b64
                        ),
                        maxMessageBytes
                    )
                )
            }
            add(
                BleProtocolCodec.encodeRouteEndEnvelope(
                    2 + chunks.size,
                    BleRouteEndPayload(
                        sessionId = snapshot.sessionId,
                        routeId = snapshot.routeId,
                        revision = snapshot.revision,
                        status = "COMPLETE",
                        chunksSent = chunks.size,
                        timestampMs = snapshot.timestampMs + 100L
                    ),
                    maxMessageBytes
                )
            )
        }

        val receiver = RouteTransferReassembler()
        var finalResult: RouteTransferReassembler.Result = RouteTransferReassembler.Result.Rejected("Empty")

        frames.forEachIndexed { frameIdx, payloadBytes ->
            assertTrue(
                "Frame $frameIdx size ${payloadBytes.size} exceeds max $maxMessageBytes",
                payloadBytes.size <= maxMessageBytes
            )
            val wireReassembled: ByteArray = if (bleMtu != null) {
                val att = BlePacketFramer.computeAttPayloadSize(bleMtu)
                val pkts = BlePacketFramer.fragment(10 + frameIdx, payloadBytes, att)
                val bleReasm = BlePacketReassembler()
                var out: ByteArray? = null
                pkts.forEach { pkt ->
                    val res = bleReasm.onPacketReceived(pkt)
                    if (res is BlePacketReassembler.ReassemblyResult.Complete) out = res.payload
                }
                assertNotNull(out)
                out!!
            } else {
                val rfFrame = RfcommFrameCodec.encodeFrame(payloadBytes)
                val res = RfcommFrameDecoder().feed(rfFrame)
                assertEquals(1, res.frames.size)
                res.frames[0]
            }

            val header = BleProtocolCodec.decodeHeader(wireReassembled, maxMessageBytes).getOrThrow()
            finalResult = when (header.type) {
                "route_meta" -> {
                    val env = BleProtocolCodec.json.decodeFromString<BleRouteMetaEnvelope>(wireReassembled.decodeToString())
                    receiver.onMetaReceived(env.payload)
                }
                "route_chunk" -> {
                    val env = BleProtocolCodec.json.decodeFromString<BleRouteChunkEnvelope>(wireReassembled.decodeToString())
                    receiver.onChunkReceived(env.payload)
                }
                "route_end" -> {
                    val env = BleProtocolCodec.json.decodeFromString<BleRouteEndEnvelope>(wireReassembled.decodeToString())
                    receiver.onEndReceived(env.payload)
                }
                else -> error("Unexpected frame type ${header.type}")
            }
        }
        return finalResult
    }

    @Test
    fun `long polyline6 route chunks reassemble cleanly over RFCOMM and BLE MTU 23 and 247`() {
        // > 5 KB polyline requires multiple chunks even over RFCOMM (2048 B) and >= 12 chunks over BLE (450 B)
        val longPolyline = "qe{eiA~c||qC" + "_ibE_ibE".repeat(680)
        val snapshot = VisteonRouteProcessor.prepareFromDirectionsRoute(
            sessionId = "nav-session-100",
            revision = 1,
            route = buildSampleDirectionsRoute(longPolyline),
            destinationName = "Airport Terminal 2",
            isSimulated = true,
            timestampMs = 1_733_160_000_000L
        )
        assertNotNull(snapshot)
        snapshot!!
        assertEquals("polyline6", snapshot.encoding)
        assertEquals(6, snapshot.precision)
        assertTrue(snapshot.totalBytes > 5000)

        // Classic RFCOMM
        val rfResult = roundTripRouteThroughTransport(
            snapshot = snapshot,
            rawChunkBytes = VisteonRouteProcessor.RFCOMM_RAW_ROUTE_CHUNK_BYTES,
            maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES,
            bleMtu = null
        )
        assertTrue(rfResult is RouteTransferReassembler.Result.Complete)
        assertEquals(longPolyline, (rfResult as RouteTransferReassembler.Result.Complete).polyline)
        assertEquals(6, rfResult.precision)

        // BLE MTU 23
        val ble23Result = roundTripRouteThroughTransport(
            snapshot = snapshot,
            rawChunkBytes = VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES,
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES,
            bleMtu = VisteonBleConstants.DEFAULT_MTU
        )
        assertTrue(ble23Result is RouteTransferReassembler.Result.Complete)
        assertEquals(longPolyline, (ble23Result as RouteTransferReassembler.Result.Complete).polyline)

        // BLE MTU 247
        val ble247Result = roundTripRouteThroughTransport(
            snapshot = snapshot,
            rawChunkBytes = VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES,
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES,
            bleMtu = VisteonBleConstants.TARGET_MTU
        )
        assertTrue(ble247Result is RouteTransferReassembler.Result.Complete)
        assertEquals(longPolyline, (ble247Result as RouteTransferReassembler.Result.Complete).polyline)
    }

    @Test
    fun `rerouting cancellation reconnect duplicate stale and clear lifecycle cases behave cleanly`() {
        val poly1 = "qe{eiA~c||qC" + "_ibE_ibE".repeat(160)
        val poly2 = "qe{eiA~c||qC" + "o}@o}@".repeat(180)
        val rev1 = VisteonRouteProcessor.prepareFromDirectionsRoute(
            sessionId = "nav-s1",
            revision = 1,
            route = buildSampleDirectionsRoute(poly1, distance = 5_000.0, duration = 400.0)
        )!!
        val rev2 = VisteonRouteProcessor.prepareFromDirectionsRoute(
            sessionId = "nav-s1",
            revision = 2,
            route = buildSampleDirectionsRoute(poly2, distance = 6_200.0, duration = 480.0)
        )!!

        val receiver = RouteTransferReassembler()

        // 1. Begin rev 1 transfer partially (chunk 0 only), then reroute rev 2 arrives and supersedes rev 1
        val chunks1 = VisteonRouteProcessor.chunkRouteBytes(rev1.utf8Bytes, VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES)
        val meta1 = BleRouteMetaPayload(
            sessionId = rev1.sessionId,
            routeId = rev1.routeId,
            revision = 1,
            encoding = "polyline6",
            precision = 6,
            totalBytes = rev1.totalBytes,
            totalChunks = chunks1.size,
            maxChunkBytes = VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES,
            sha256Full = rev1.sha256Full,
            totalDistanceMeters = rev1.totalDistanceMeters,
            totalDurationSeconds = rev1.totalDurationSeconds,
            timestampMs = 1_000L
        )
        assertTrue(receiver.onMetaReceived(meta1) is RouteTransferReassembler.Result.AcceptedMeta)
        assertTrue(
            receiver.onChunkReceived(
                BleRouteChunkPayload(rev1.sessionId, rev1.routeId, 1, 0, chunks1.size, chunks1[0])
            ) is RouteTransferReassembler.Result.AcceptedChunk
        )

        // Rev 1 canceled/superseded before completion -> trailing stale chunk from rev 1 must be rejected!
        val chunks2 = VisteonRouteProcessor.chunkRouteBytes(rev2.utf8Bytes, VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES)
        val meta2 = BleRouteMetaPayload(
            sessionId = rev2.sessionId,
            routeId = rev2.routeId,
            revision = 2,
            encoding = "polyline6",
            precision = 6,
            totalBytes = rev2.totalBytes,
            totalChunks = chunks2.size,
            maxChunkBytes = VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES,
            sha256Full = rev2.sha256Full,
            totalDistanceMeters = rev2.totalDistanceMeters,
            totalDurationSeconds = rev2.totalDurationSeconds,
            timestampMs = 2_000L
        )
        assertTrue(receiver.onMetaReceived(meta2) is RouteTransferReassembler.Result.AcceptedMeta)
        assertTrue(
            receiver.onChunkReceived(
                BleRouteChunkPayload(rev1.sessionId, rev1.routeId, 1, 1, chunks1.size, chunks1[1])
            ) is RouteTransferReassembler.Result.Rejected
        )

        // Complete rev 2 -> duplicate chunk rejected, final SHA-256 verified
        chunks2.forEachIndexed { idx, b64 ->
            assertTrue(
                receiver.onChunkReceived(
                    BleRouteChunkPayload(rev2.sessionId, rev2.routeId, 2, idx, chunks2.size, b64)
                ) is RouteTransferReassembler.Result.AcceptedChunk
            )
        }
        // Duplicate chunk 0 rejected
        assertTrue(
            receiver.onChunkReceived(
                BleRouteChunkPayload(rev2.sessionId, rev2.routeId, 2, 0, chunks2.size, chunks2[0])
            ) is RouteTransferReassembler.Result.Rejected
        )
        val rev2End = receiver.onEndReceived(
            BleRouteEndPayload(rev2.sessionId, rev2.routeId, 2, "COMPLETE", chunks2.size, 2_500L)
        )
        assertTrue(rev2End is RouteTransferReassembler.Result.Complete)
        assertEquals(poly2, (rev2End as RouteTransferReassembler.Result.Complete).polyline)
        assertNotNull(receiver.currentCommittedKey())

        // Stale rev 1 replay MUST be rejected once rev 2 is committed
        assertTrue(receiver.onMetaReceived(meta1) is RouteTransferReassembler.Result.Rejected)
        // Duplicate rev 2 replay inside same receiver also rejected until reconnect reset/clear
        assertTrue(receiver.onMetaReceived(meta2) is RouteTransferReassembler.Result.Rejected)

        // Clear route on navigation finish/cancel -> clears committed route and allows reconnect sync on fresh session
        val clearPayload = BleProtocolCodec.encodeRouteClearEnvelope(
            messageId = 88,
            clear = org.maplibre.navigation.android.example.visteon.ble.BleRouteClearPayload(
                sessionId = "nav-s1",
                reason = "NAV_ENDED_OR_CANCELED",
                timestampMs = 3_000L
            )
        )
        val decodedClear = BleProtocolCodec.json.decodeFromString<BleRouteClearEnvelope>(clearPayload.decodeToString())
        val clearedRes = receiver.onClearReceived(decodedClear.payload.sessionId, decodedClear.payload.reason)
        assertTrue(clearedRes is RouteTransferReassembler.Result.Cleared)
        assertNull(receiver.currentCommittedKey())
    }

    @Test
    fun `route queue priority never blocks control telemetry or notifications and nav state includes progress`() {
        // RFCOMM write queue priority: CONTROL > TELEMETRY > NOTIFICATION > MEDIA > ROUTE > ARTWORK
        val rfQueue = RfcommWriteQueue(maxQueueSize = 16)
        assertTrue(rfQueue.enqueue(1, RfcommWriteQueue.Priority.ARTWORK, byteArrayOf(1)))
        assertTrue(rfQueue.enqueue(2, RfcommWriteQueue.Priority.ROUTE, byteArrayOf(2)))
        assertTrue(rfQueue.enqueue(3, RfcommWriteQueue.Priority.MEDIA, byteArrayOf(3)))
        assertTrue(rfQueue.enqueue(4, RfcommWriteQueue.Priority.NOTIFICATION, byteArrayOf(4)))
        assertTrue(rfQueue.enqueue(5, RfcommWriteQueue.Priority.TELEMETRY, byteArrayOf(5)))
        assertTrue(rfQueue.enqueue(6, RfcommWriteQueue.Priority.CONTROL, byteArrayOf(6)))

        val rfOrder = mutableListOf<Int>()
        while (true) {
            val item = rfQueue.takeNextToWrite() ?: break
            rfOrder.add(item.id)
            rfQueue.finishInFlight(true)
        }
        assertEquals(listOf(6, 5, 4, 3, 2, 1), rfOrder)

        // BLE GATT queue priority: CONTROL > TELEMETRY > NOTIFICATION > ROUTE > ARTWORK
        val bleQueue = BleGattOperationQueue(maxQueueSize = 16, operationTimeoutMs = 5_000L)
        val bleOrder = mutableListOf<String>()
        bleQueue.enqueue("seed", BleGattOperationQueue.Priority.CONTROL, execute = { bleOrder.add("seed"); true })
        bleQueue.enqueue("art-0", BleGattOperationQueue.Priority.ARTWORK, groupId = 1, execute = { bleOrder.add("art-0"); true })
        bleQueue.enqueue("rte-0", BleGattOperationQueue.Priority.ROUTE, groupId = 2, execute = { bleOrder.add("rte-0"); true })
        bleQueue.enqueue("notif-0", BleGattOperationQueue.Priority.NOTIFICATION, groupId = 3, execute = { bleOrder.add("notif-0"); true })
        bleQueue.enqueue("nav-0", BleGattOperationQueue.Priority.TELEMETRY, groupId = 4, execute = { bleOrder.add("nav-0"); true })
        bleQueue.enqueue("ctrl-0", BleGattOperationQueue.Priority.CONTROL, execute = { bleOrder.add("ctrl-0"); true })
        repeat(6) { bleQueue.onOperationCompleted(true) }
        assertEquals(listOf("seed", "ctrl-0", "nav-0", "notif-0", "rte-0", "art-0"), bleOrder)

        // Additive nav_state payload includes session, routeId, revision, total/traveled/fraction progress
        val navState = VisteonNavigationState(
            isNavigating = true,
            isSimulated = false,
            sessionId = "nav-s9",
            routeId = "abc123def4560001",
            routeRevision = 2,
            routeTotalDistanceMeters = 10_000.0,
            routeDistanceTraveledMeters = 2_500.0,
            routeProgressFraction = 0.25f,
            routeDistanceRemainingMeters = 7_500.0,
            timestampMs = 5_000L
        )
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(77, navState, VisteonBleConstants.MAX_MESSAGE_BYTES)
        val decodedNav = BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(navBytes.decodeToString())
        assertEquals("nav-s9", decodedNav.payload.sessionId)
        assertEquals("abc123def4560001", decodedNav.payload.routeId)
        assertEquals(2, decodedNav.payload.routeRevision)
        assertEquals(10_000.0, decodedNav.payload.routeTotalDistanceMeters)
        assertEquals(2_500.0, decodedNav.payload.routeDistanceTraveledMeters)
        assertEquals(0.25f, decodedNav.payload.routeProgressFraction)

        // GET_ROUTE command triggers sync cleanly
        var routeRequested = false
        val dispatcher = BleCommandDispatcher(
            object : NavigationCommandHandler {
                override fun currentNavigationState() = navState
                override fun onGetRouteRequested(): Boolean {
                    routeRequested = true
                    return true
                }
                override fun setMuted(muted: Boolean) = NavCommandExecutionResult(true, BleStatusCode.OK, "ok")
                override fun stopNavigation() = NavCommandExecutionResult(true, BleStatusCode.OK, "ok")
            }
        )
        val cmdBytes = BleProtocolCodec.encodeCommandEnvelope(91, "GET_ROUTE")
        val cmdRes = dispatcher.dispatch(cmdBytes, isAuthorizedSource = true)
        assertTrue(cmdRes.ok)
        assertTrue(routeRequested)
        assertEquals("nav-s9", cmdRes.data["sid"])
        assertEquals("2", cmdRes.data["rev"])
    }
}
