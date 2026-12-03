package org.maplibre.navigation.android.example.visteon.comm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkChunkEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkEndEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkMetaEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleAvailabilityPayload
import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleCommandEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleCommandResultEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleDeviceInfoEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleDeviceInfoPayload
import org.maplibre.navigation.android.example.visteon.ble.BleGattOperationQueue
import org.maplibre.navigation.android.example.visteon.ble.BleMediaEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleMessageType
import org.maplibre.navigation.android.example.visteon.ble.BleNavEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationEventEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationStateEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BlePacketFramer
import org.maplibre.navigation.android.example.visteon.ble.BlePacketReassembler
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.BleRouteChunkEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteClearEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteEndEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteMetaEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.BleVehicleTelemetryEnvelope
import org.maplibre.navigation.android.example.visteon.ble.NavigationCommandHandler
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.location.SpeedLimitSource
import org.maplibre.navigation.core.models.MaxSpeed
import org.maplibre.navigation.core.models.SpeedLimit
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameCodec
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameDecoder
import org.maplibre.navigation.android.example.visteon.classic.RfcommWriteQueue
import org.maplibre.navigation.android.example.visteon.media.ArtworkTransferReassembler
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.android.example.visteon.route.RouteTransferReassembler
import java.io.File

class DashboardIntegrationReadinessTest {

    private fun resolveFixturesDir(): File {
        val candidates = listOf(
            File("docs/protocol-fixtures"),
            File("../docs/protocol-fixtures")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate docs/protocol-fixtures from ${File(".").absolutePath}")
    }

    @Test
    fun `all machine-readable protocol fixtures parse against production schemas and verify route and artwork integrity`() {
        val fixturesDir = resolveFixturesDir()
        val files = fixturesDir.listFiles { _, name -> name.endsWith(".json") }?.sortedBy { it.name }
            ?: emptyList()
        assertEquals("Expected 12 consolidated fixture files", 12, files.size)

        val json = BleProtocolCodec.json
        val routeReasm = RouteTransferReassembler()
        val artReasm = ArtworkTransferReassembler()
        var routeCompleted = false
        var artworkCompleted = false

        files.forEach { file ->
            val root = json.parseToJsonElement(file.readText()).jsonObject
            assertTrue("${file.name} missing scenario", root.containsKey("scenario"))
            val expected: JsonArray = root["expected_receiver_outcomes"]!!.jsonArray
            assertTrue("${file.name} needs expected_receiver_outcomes", expected.isNotEmpty())

            val frames = root["frames"]!!.jsonArray
            assertTrue("${file.name} needs frames", frames.isNotEmpty())
            frames.forEach { frameEl ->
                val rawText = frameEl.toString()
                val header = json.decodeFromString<org.maplibre.navigation.android.example.visteon.ble.BleGenericHeader>(rawText)
                assertEquals(VisteonBleConstants.PROTOCOL_VERSION, header.version)
                when (header.type) {
                    BleMessageType.DEVICE_INFO -> json.decodeFromString<BleDeviceInfoEnvelope>(rawText)
                    BleMessageType.NAV_STATE -> json.decodeFromString<BleNavEnvelope>(rawText)
                    BleMessageType.VEHICLE_STATE -> json.decodeFromString<BleVehicleTelemetryEnvelope>(rawText)
                    BleMessageType.ROUTE_META -> {
                        val env = json.decodeFromString<BleRouteMetaEnvelope>(rawText)
                        if (file.name.startsWith("04_")) {
                            assertTrue(routeReasm.onMetaReceived(env.payload) is RouteTransferReassembler.Result.AcceptedMeta)
                        }
                    }
                    BleMessageType.ROUTE_CHUNK -> {
                        val env = json.decodeFromString<BleRouteChunkEnvelope>(rawText)
                        if (file.name.startsWith("04_")) {
                            assertTrue(routeReasm.onChunkReceived(env.payload) is RouteTransferReassembler.Result.AcceptedChunk)
                        }
                    }
                    BleMessageType.ROUTE_END -> {
                        val env = json.decodeFromString<BleRouteEndEnvelope>(rawText)
                        if (file.name.startsWith("04_")) {
                            val res = routeReasm.onEndReceived(env.payload)
                            assertTrue("Route fixture SHA-256 verify failed: $res", res is RouteTransferReassembler.Result.Complete)
                            routeCompleted = true
                        }
                    }
                    BleMessageType.ROUTE_CLEAR -> json.decodeFromString<BleRouteClearEnvelope>(rawText)
                    BleMessageType.MEDIA_STATE -> json.decodeFromString<BleMediaEnvelope>(rawText)
                    BleMessageType.ARTWORK_META -> {
                        val env = json.decodeFromString<BleArtworkMetaEnvelope>(rawText)
                        if (file.name.startsWith("07_")) {
                            assertTrue(artReasm.onMeta(env.payload.artworkId, env.payload.totalBytes, env.payload.totalChunks, env.payload.sha256Full))
                        }
                    }
                    BleMessageType.ARTWORK_CHUNK -> {
                        val env = json.decodeFromString<BleArtworkChunkEnvelope>(rawText)
                        if (file.name.startsWith("07_")) {
                            assertTrue(artReasm.onChunk(env.payload.artworkId, env.payload.sequence, env.payload.totalChunks, env.payload.dataBase64))
                        }
                    }
                    BleMessageType.ARTWORK_END -> {
                        val env = json.decodeFromString<BleArtworkEndEnvelope>(rawText)
                        if (file.name.startsWith("07_")) {
                            val res = artReasm.onEnd(env.payload.artworkId, env.payload.status)
                            assertTrue("Artwork fixture SHA-256 verify failed", res.isSuccess)
                            artworkCompleted = true
                        }
                    }
                    BleMessageType.NOTIF_EVENT -> json.decodeFromString<BleNotificationEventEnvelope>(rawText)
                    BleMessageType.NOTIF_STATE -> json.decodeFromString<BleNotificationStateEnvelope>(rawText)
                    BleMessageType.COMMAND -> json.decodeFromString<BleCommandEnvelope>(rawText)
                    BleMessageType.COMMAND_RESULT -> json.decodeFromString<BleCommandResultEnvelope>(rawText)
                    else -> error("Unexpected frame type '${header.type}' in ${file.name}")
                }
            }
        }
        assertTrue(routeCompleted)
        assertTrue(artworkCompleted)
    }

    @Test
    fun `capabilities distinguish static support from denied permissions and dispatch GET_CAPABILITIES GET_SYNC and PING`() {
        val deniedAvail = BleAvailabilityPayload(
            hasLocationPermission = false,
            hasNotificationAccess = false,
            isGpsAvailable = false,
            isNavigationActive = false,
            isDashboardTrackingEnabled = true,
            isSimulationEnabled = false,
            hasActiveMediaSession = false,
            isBluetoothReady = true
        )
        val caps = BleProtocolCodec.buildAndroidCapabilitiesPayload(
            deviceId = "visteon-android",
            model = "TestHost",
            firmwareVersion = "day6c.4-v1",
            activeTransport = VisteonTransportType.BLE_GATT.name,
            maxMtu = 23,
            availability = deniedAvail,
            timestampMs = 1733200000000L
        )
        assertTrue(caps.capabilities.containsAll(listOf("nav", "route", "veh", "sim", "sim_scenarios", "media", "art", "notif", "call_alert")))
        assertFalse(caps.availability!!.hasLocationPermission)
        assertFalse(caps.availability!!.hasNotificationAccess)

        val encoded = BleProtocolCodec.encodeDeviceInfoEnvelope(1, caps, VisteonBleConstants.MAX_MESSAGE_BYTES)
        assertTrue("dev_info (${encoded.size} B) must fit <= 1024 B BLE cap", encoded.size <= VisteonBleConstants.MAX_MESSAGE_BYTES)

        // Round-trip MTU 23, MTU 247, and RFCOMM
        listOf(23, 247).forEach { mtu ->
            val att = BlePacketFramer.computeAttPayloadSize(mtu)
            val pkts = BlePacketFramer.fragment(11, encoded, att)
            val r = BlePacketReassembler()
            var out: ByteArray? = null
            pkts.forEach { p ->
                val res = r.onPacketReceived(p)
                if (res is BlePacketReassembler.ReassemblyResult.Complete) out = res.payload
            }
            assertArrayEquals(encoded, out)
        }
        val rf = RfcommFrameDecoder().feed(RfcommFrameCodec.encodeFrame(encoded))
        assertArrayEquals(encoded, rf.frames.single())

        var capCalls = 0
        var syncCalls = 0
        val dispatcher = BleCommandDispatcher(
            navHandler = object : NavigationCommandHandler {
                override fun currentNavigationState() = VisteonNavigationState.IDLE
                override fun onGetCapabilitiesRequested(): BleDeviceInfoPayload {
                    capCalls++
                    return caps
                }
                override fun onGetSyncRequested(): Boolean {
                    syncCalls++
                    return true
                }
                override fun setMuted(muted: Boolean) = NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "Idle")
                override fun stopNavigation() = NavCommandExecutionResult(false, BleStatusCode.INVALID_STATE, "Idle")
            }
        )

        val pingRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(501, BleCommandName.PING, mapOf("t0" to "424242")),
            isAuthorizedSource = true
        )
        assertTrue(pingRes.ok)
        assertEquals("424242", pingRes.data["echo_t0"])

        val capRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(502, BleCommandName.GET_CAPABILITIES),
            isAuthorizedSource = true
        )
        assertTrue(capRes.ok)
        assertNotNull(capRes.deviceInfo)
        assertEquals(1, capCalls)

        val syncRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(503, BleCommandName.GET_SYNC),
            isAuthorizedSource = true
        )
        assertTrue(syncRes.ok)
        assertEquals(1, syncCalls)

        val unauthSync = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(504, BleCommandName.GET_SYNC),
            isAuthorizedSource = false
        )
        assertFalse(unauthSync.ok)
        assertEquals(BleStatusCode.UNAUTHORIZED, unauthSync.code)
    }

    @Test
    fun `ble atomic groups never split mid-transfer under congestion and rfcomm separates nav and veh coalescing`() {
        val executedTags = mutableListOf<String>()
        val abortedCountByGroup = mutableMapOf<Int, Int>()
        val q = BleGattOperationQueue(maxQueueSize = 10, operationTimeoutMs = 2_000L)

        // Start a 4-fragment ROUTE group (groupId=101); op#1 stays in-flight
        q.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.ROUTE,
            groupId = 101,
            operations = (1..4).map { idx ->
                BleGattOperationQueue.GroupItem(
                    tag = "rte#101[$idx/4]",
                    execute = {
                        executedTags.add("rte#101[$idx/4]")
                        true
                    }
                )
            }
        )
        // Queue a 4-fragment ARTWORK group (groupId=202)
        q.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.ARTWORK,
            groupId = 202,
            operations = (1..4).map { idx ->
                BleGattOperationQueue.GroupItem(
                    tag = "art#202[$idx/4]",
                    execute = {
                        executedTags.add("art#202[$idx/4]")
                        true
                    },
                    onDone = { ok -> if (!ok) abortedCountByGroup[202] = (abortedCountByGroup[202] ?: 0) + 1 }
                )
            }
        )

        // Now push NOTIFICATION + CONTROL ops forcing saturation (> 10 ops)
        assertTrue(
            q.enqueue(
                tag = "notif#301",
                priority = BleGattOperationQueue.Priority.NOTIFICATION,
                groupId = 301,
                execute = { executedTags.add("notif#301"); true }
            )
        )
        assertTrue(
            q.enqueue(
                tag = "cmd#401",
                priority = BleGattOperationQueue.Priority.CONTROL,
                groupId = 401,
                execute = { executedTags.add("cmd#401"); true }
            )
        )
        assertTrue(q.pendingCount() <= 10)

        // Drain all queued ops deterministically
        repeat(20) {
            q.onOperationCompleted(true)
        }

        // In-flight ROUTE group 101 must finish ALL 4 fragments contiguously BEFORE CONTROL/NOTIFICATION
        val idx1 = executedTags.indexOf("rte#101[1/4]")
        val idx4 = executedTags.indexOf("rte#101[4/4]")
        assertEquals(0, idx1)
        assertEquals(3, idx4)
        assertEquals("cmd#401", executedTags[4])
        assertEquals("notif#301", executedTags[5])
        // When ARTWORK group 202 was shed due to queue bound, ALL 4 fragments of group 202 were shed cleanly (never partial)
        assertTrue(abortedCountByGroup[202] == 4 || executedTags.count { it.startsWith("art#202") } == 4)

        // RFCOMM write queue: veh_state must NOT coalesce nav_state when both enqueued concurrently
        val rfQueue = RfcommWriteQueue(maxQueueSize = 8)
        assertTrue(rfQueue.enqueue(1, RfcommWriteQueue.Priority.TELEMETRY, byteArrayOf(1), coalesceKey = "nav_state"))
        assertTrue(rfQueue.enqueue(2, RfcommWriteQueue.Priority.TELEMETRY, byteArrayOf(2), coalesceKey = "veh_state"))
        assertEquals(2, rfQueue.depth())
        // Newer nav_state replaces older nav_state while keeping veh_state
        assertTrue(rfQueue.enqueue(3, RfcommWriteQueue.Priority.TELEMETRY, byteArrayOf(3), coalesceKey = "nav_state"))
        assertEquals(2, rfQueue.depth())
        val first = rfQueue.takeNextToWrite()!!
        rfQueue.finishInFlight(true)
        val second = rfQueue.takeNextToWrite()!!
        assertEquals(setOf(2, 3), setOf(first.id, second.id))
    }

    @Test
    fun `nav_state preserves stable man_id across step ticks and detects maneuver change`() {
        val step2a = VisteonNavigationState(
            isNavigating = true,
            maneuverId = "L0-S2:turn:left",
            maneuverTypeRaw = "turn",
            maneuverModifierRaw = "left",
            stepDistanceRemainingMeters = 200.0,
            timestampMs = 1000L
        )
        val step2b = step2a.copy(
            stepDistanceRemainingMeters = 199.98,
            timestampMs = 2000L
        )
        val step3 = step2a.copy(
            maneuverId = "L0-S3:turn:left",
            stepDistanceRemainingMeters = 350.0,
            timestampMs = 3000L
        )
        assertEquals("L0-S2:turn:left", BleProtocolCodec.toNavTelemetryPayload(step2a).maneuverId)
        assertEquals(BleProtocolCodec.changeSignature(step2a), BleProtocolCodec.changeSignature(step2b))
        assertFalse(BleProtocolCodec.changeSignature(step2a) == BleProtocolCodec.changeSignature(step3))

        // Speed limit resolution: real missing/unknown stays UNKNOWN, real annotation converts cleanly, simulated is never tagged as real
        val realMissing = VisteonNavigationBridge.resolveSpeedLimitFromMaxSpeed(null, isSimulated = false, simulatedLimitKmh = 60f)
        assertEquals(null, realMissing.first)
        assertEquals(SpeedLimitSource.UNKNOWN, realMissing.second)
        assertFalse(realMissing.third)

        val realUnknown = VisteonNavigationBridge.resolveSpeedLimitFromMaxSpeed(
            MaxSpeed(speed = null, unit = null, unknown = true, none = null),
            isSimulated = false,
            simulatedLimitKmh = 60f
        )
        assertEquals(SpeedLimitSource.UNKNOWN, realUnknown.second)
        assertFalse(realUnknown.third)

        val realMph = VisteonNavigationBridge.resolveSpeedLimitFromMaxSpeed(
            MaxSpeed(speed = 45, unit = SpeedLimit.Unit.MPH, unknown = false, none = false),
            isSimulated = false,
            simulatedLimitKmh = 60f
        )
        assertEquals(45f * 1.60934f, realMph.first!!, 0.05f)
        assertEquals(SpeedLimitSource.ROUTE_ANNOTATION, realMph.second)
        assertTrue(realMph.third)

        val simLimit = VisteonNavigationBridge.resolveSpeedLimitFromMaxSpeed(null, isSimulated = true, simulatedLimitKmh = 60f)
        assertEquals(60f, simLimit.first!!, 0.01f)
        assertEquals(SpeedLimitSource.SIMULATED, simLimit.second)
        assertTrue(simLimit.third)
    }
}
