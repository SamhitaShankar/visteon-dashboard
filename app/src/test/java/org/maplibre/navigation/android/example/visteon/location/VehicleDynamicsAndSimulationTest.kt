package org.maplibre.navigation.android.example.visteon.location

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleMessageType
import org.maplibre.navigation.android.example.visteon.ble.BleNavEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BlePacketFramer
import org.maplibre.navigation.android.example.visteon.ble.BlePacketReassembler
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.BleVehicleTelemetryEnvelope
import org.maplibre.navigation.android.example.visteon.ble.NavigationCommandHandler
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameCodec
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameDecoder
import org.maplibre.navigation.android.example.visteon.classic.VisteonClassicConstants
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.core.location.Location
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.navigation.core.models.RouteOptions
import org.maplibre.navigation.core.models.UnitType
import org.maplibre.spatialk.geojson.Position
import org.maplibre.spatialk.polyline.PolylineEncoding
import kotlin.math.abs

class VehicleDynamicsAndSimulationTest {

    private fun buildTestRoute(
        positions: List<Position> = listOf(
            Position(longitude = 80.2000, latitude = 13.0000),
            Position(longitude = 80.2060, latitude = 13.0000),
            Position(longitude = 80.2120, latitude = 13.0000)
        ),
        distance: Double = 1300.0,
        duration: Double = 120.0
    ): DirectionsRoute {
        val polyline6 = PolylineEncoding.encode(positions, precision = 6)
        return DirectionsRoute(
            geometry = polyline6,
            legs = emptyList(),
            distance = distance,
            duration = duration,
            routeOptions = RouteOptions(
                baseUrl = "https://valhalla.routing",
                profile = "valhalla",
                user = "valhalla",
                accessToken = "valhalla",
                voiceUnits = UnitType.METRIC,
                coordinates = listOf(positions.first(), positions.last()),
                requestUuid = "test-route"
            )
        )
    }

    @Test
    fun `coordinate validation accepts valid equator and prime meridian coordinates and rejects NaN or out of bounds`() {
        assertTrue(VehicleGeoMath.isValidCoordinate(0.0, 25.0))
        assertTrue(VehicleGeoMath.isValidCoordinate(12.5, 0.0))
        assertTrue(VehicleGeoMath.isValidCoordinate(0.0, 0.0))
        assertFalse(VehicleGeoMath.isValidCoordinate(Double.NaN, 80.0))
        assertFalse(VehicleGeoMath.isValidCoordinate(13.0, Double.POSITIVE_INFINITY))
        assertFalse(VehicleGeoMath.isValidCoordinate(90.5, 80.0))
        assertFalse(VehicleGeoMath.isValidCoordinate(13.0, -181.0))

        val processor = VehicleDynamicsProcessor()
        processor.updateContext(
            trackingMode = VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS,
            hasLocationPermission = true,
            isGpsAvailable = true,
            isNavigating = false
        )

        val eqState = processor.onLocationSample(
            RawLocationSample(
                latitude = 0.0,
                longitude = 0.0,
                gpsSpeedMps = 8.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 1_000_000L,
                monotonicElapsedMs = 10_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertTrue(eqState.isLocationValid)
        assertEquals(0.0, eqState.latitude!!, 0.0001)
        assertEquals(0.0, eqState.longitude!!, 0.0001)

        val rejected = processor.onLocationSample(
            RawLocationSample(
                latitude = Double.NaN,
                longitude = 80.2,
                gpsSpeedMps = 12.0f,
                fixTimestampMs = 1_001_000L,
                monotonicElapsedMs = 11_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertEquals(0.0, rejected.latitude!!, 0.0001)
    }

    @Test
    fun `real gps acceleration calculation uses monotonic intervals and guards short or excessive gaps and out-of-order samples`() {
        val processor = VehicleDynamicsProcessor(staleThresholdMs = 5_000L)
        processor.updateContext(
            trackingMode = VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS,
            hasLocationPermission = true,
            isGpsAvailable = true,
            isNavigating = false
        )

        // Initial moving sample
        val s1 = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.00000,
                longitude = 80.20000,
                gpsSpeedMps = 10.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 10_000L,
                monotonicElapsedMs = 1_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertEquals(10.0f, s1.speedMps!!, 0.1f)
        assertNull(s1.longitudinalAccelerationMps2)

        // Too-short interval (< 200 ms) should NOT produce noisy differentiation
        val sTooShort = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.00001,
                longitude = 80.20001,
                gpsSpeedMps = 12.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 10_050L,
                monotonicElapsedMs = 1_050L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertNull(sTooShort.longitudinalAccelerationMps2)

        // Normal ~1000 ms acceleration step -> positive filtered acceleration
        val sAccel = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.00010,
                longitude = 80.20000,
                gpsSpeedMps = 14.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 11_050L,
                monotonicElapsedMs = 2_050L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertTrue("Expected positive longitudinal acceleration", (sAccel.longitudinalAccelerationMps2 ?: 0f) > 0.5f)
        assertTrue(sAccel.isMoving == true)

        // Duplicate / out-of-order monotonic timestamp must be ignored completely
        val afterOutOfOrder = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.00020,
                longitude = 80.20000,
                gpsSpeedMps = 25.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 10_500L,
                monotonicElapsedMs = 1_500L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertEquals(sAccel.speedMps!!, afterOutOfOrder.speedMps!!, 0.01f)

        // Duplicate identical monotonic + fix timestamp ignored
        val afterDup = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.00020,
                longitude = 80.20000,
                gpsSpeedMps = 25.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 11_050L,
                monotonicElapsedMs = 2_050L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertEquals(sAccel.speedMps!!, afterDup.speedMps!!, 0.01f)

        // Excessive gap (> 5000 ms) transitions stale and suppresses cross-gap accel differentiation
        val stale = processor.evaluateFreshness(nowMonotonicMs = 8_000L, nowEpochMs = 17_000L)
        assertEquals(VehicleTelemetryStatus.STALE, stale.status)
        assertFalse(stale.isLocationFresh)
        assertNull(stale.longitudinalAccelerationMps2)

        val recovered = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.00050,
                longitude = 80.20000,
                gpsSpeedMps = 5.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 18_500L,
                monotonicElapsedMs = 9_500L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertEquals(VehicleTelemetryStatus.ACTIVE, recovered.status)
        assertNull("Accel must reset across stale gap", recovered.longitudinalAccelerationMps2)
    }

    @Test
    fun `haversine speed fallback works when gps speed missing and suppresses stationary drift and noisy fixes`() {
        val processor = VehicleDynamicsProcessor()
        processor.updateContext(
            trackingMode = VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS,
            hasLocationPermission = true,
            isGpsAvailable = true,
            isNavigating = false
        )

        // Stationary jitter (~1m wobble within horizontal accuracy noise floor) -> snapped to 0 m/s
        processor.onLocationSample(
            RawLocationSample(
                latitude = 13.000000,
                longitude = 80.200000,
                gpsSpeedMps = 0.20f,
                horizontalAccuracyMeters = 8.0f,
                fixTimestampMs = 1_000L,
                monotonicElapsedMs = 1_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        val stationary = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.000009,
                longitude = 80.200000,
                gpsSpeedMps = 0.25f,
                horizontalAccuracyMeters = 8.0f,
                fixTimestampMs = 2_000L,
                monotonicElapsedMs = 2_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertEquals(0.0f, stationary.speedMps!!, 0.01f)
        assertFalse(stationary.isMoving ?: true)

        // Missing gpsSpeed + good accuracy over 1000ms moving ~15m (~0.000135 deg lat) -> derived speed ~15 m/s
        processor.onLocationSample(
            RawLocationSample(
                latitude = 13.001000,
                longitude = 80.200000,
                gpsSpeedMps = null,
                horizontalAccuracyMeters = 5.0f,
                fixTimestampMs = 4_000L,
                monotonicElapsedMs = 4_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        val derived = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.001135,
                longitude = 80.200000,
                gpsSpeedMps = null,
                horizontalAccuracyMeters = 5.0f,
                fixTimestampMs = 5_000L,
                monotonicElapsedMs = 5_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertTrue("Expected derived Haversine speed > 10 m/s, was ${derived.speedMps}", (derived.speedMps ?: 0f) > 10f)

        // Noisy accuracy (> 30m) should suppress acceleration calculation even if speed present
        val noisy = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.001300,
                longitude = 80.200000,
                gpsSpeedMps = 22.0f,
                horizontalAccuracyMeters = 60.0f,
                fixTimestampMs = 6_000L,
                monotonicElapsedMs = 6_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertNull("Acceleration should be suppressed on poor horizontal accuracy", noisy.longitudinalAccelerationMps2)
    }

    @Test
    fun `source transitions between real gps and simulation reset differentiation baseline cleanly`() {
        val processor = VehicleDynamicsProcessor()
        processor.updateContext(
            trackingMode = VehicleTrackingMode.NAVIGATING_REAL_GPS,
            hasLocationPermission = true,
            isGpsAvailable = true,
            isNavigating = true
        )
        processor.onLocationSample(
            RawLocationSample(
                latitude = 13.0,
                longitude = 80.2,
                gpsSpeedMps = 15.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 1_000L,
                monotonicElapsedMs = 1_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )

        val simSample = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.001,
                longitude = 80.201,
                gpsSpeedMps = 2.0f,
                horizontalAccuracyMeters = 3.0f,
                fixTimestampMs = 2_000L,
                monotonicElapsedMs = 2_000L,
                source = VehicleLocationSource.SIMULATED,
                simulatedAccelerationMps2 = 1.5f
            )
        )
        assertEquals(VehicleLocationSource.SIMULATED, simSample.locationSource)
        assertEquals(VehicleTrackingMode.NAVIGATING_SIMULATED, simSample.trackingMode)
        assertEquals(1.5f, simSample.longitudinalAccelerationMps2!!, 0.01f)

        // Switching back to real GPS must not compute spike against simulator speed
        processor.updateContext(
            trackingMode = VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS,
            hasLocationPermission = true,
            isGpsAvailable = true,
            isNavigating = false
        )
        val backToReal = processor.onLocationSample(
            RawLocationSample(
                latitude = 13.002,
                longitude = 80.202,
                gpsSpeedMps = 20.0f,
                horizontalAccuracyMeters = 4.0f,
                fixTimestampMs = 3_000L,
                monotonicElapsedMs = 3_000L,
                source = VehicleLocationSource.REAL_GPS
            )
        )
        assertEquals(VehicleLocationSource.REAL_GPS, backToReal.locationSource)
        assertNull("First real fix after source switch must clear stale accel", backToReal.longitudinalAccelerationMps2)
    }

    @Test
    fun `variable speed simulator produces coherent acceleration cruising braking stop and arrival along route`() {
        val route = buildTestRoute()
        val observed = mutableListOf<RawLocationSample>()
        val sim = VariableSpeedRouteSimulator(
            initialRoute = route,
            maxAccelMps2 = 2.6f,
            maxBrakeMps2 = 3.5f,
            sampleSink = { observed.add(it) }
        )

        // Start stationary at t=0..1.5s
        var sample = sim.stepBy(250L, nowEpochMs = 10_000L, nowMonotonicMs = 1_000L)!!
        assertEquals(0f, sample.gpsSpeedMps!!, 0.01f)

        // Run past 1.5s start hold into gradual acceleration
        var t = 1_250L
        repeat(16) { // +4.0 s -> t=5.25s
            t += 250L
            sample = sim.stepBy(250L, nowEpochMs = 10_000L + t, nowMonotonicMs = t)!!
        }
        assertTrue("Expected positive speed during acceleration", sample.gpsSpeedMps!! > 5.0f)
        assertTrue("Expected positive accel during ramp-up", (sample.simulatedAccelerationMps2 ?: 0f) > 0.5f)
        val distAfterAccel = sim.simState.value.distanceTraveledMeters
        assertTrue(distAfterAccel > 10.0)

        // Manual target speed + braking
        sim.setManualTargetSpeedKmh(72f)
        repeat(20) {
            t += 250L
            sample = sim.stepBy(250L, nowEpochMs = 10_000L + t, nowMonotonicMs = t)!!
        }
        assertTrue("Expected speed >= 15 m/s towards 72 km/h", sample.gpsSpeedMps!! >= 15f)

        sim.brakeBy(40f)
        t += 250L
        val brakeSample = sim.stepBy(250L, nowEpochMs = 10_000L + t, nowMonotonicMs = t)!!
        assertTrue("Expected negative acceleration on brake command", (brakeSample.simulatedAccelerationMps2 ?: 0f) < -1.0f)

        // Cruise & stop
        sim.cruiseAtCurrentSpeed()
        assertEquals(SimDrivingMode.CRUISING, sim.simState.value.mode)

        sim.stopVehicle()
        repeat(30) {
            t += 250L
            sample = sim.stepBy(250L, nowEpochMs = 10_000L + t, nowMonotonicMs = t)!!
        }
        assertEquals(0f, sample.gpsSpeedMps!!, 0.05f)
        assertEquals(0f, sample.simulatedAccelerationMps2!!, 0.05f)

        // Re-enable auto profile and run until route completion / arrival
        sim.setAutoDrivingProfile()
        var steps = 0
        while (!sim.simState.value.hasArrived && steps < 600) {
            t += 250L
            sample = sim.stepBy(250L, nowEpochMs = 10_000L + t, nowMonotonicMs = t)!!
            steps++
        }
        assertTrue("Simulator should arrive at route end", sim.simState.value.hasArrived)
        assertEquals(0f, sim.simState.value.speedMps, 0.05f)

        // Reroute assignment preserves synchronization cleanly and resets traveled progress on new route
        val reroute = buildTestRoute(
            positions = listOf(
                Position(longitude = 80.2120, latitude = 13.0000),
                Position(longitude = 80.2120, latitude = 13.0080)
            ),
            distance = 890.0,
            duration = 90.0
        )
        sim.assignRoute(reroute)
        assertFalse(sim.simState.value.hasArrived)
        assertTrue(abs(sim.simState.value.distanceTraveledMeters) < 0.01)

        // Off-route override preserves injected coordinates
        val offRouteLoc = Location(latitude = 13.0500, longitude = 80.2500, speedMetersPerSeconds = 10f)
        sim.triggerOffRouteOverride(offRouteLoc)
        val lastLoc = kotlinx.coroutines.runBlocking { sim.getLastLocation() }
        assertEquals(13.0500, lastLoc!!.latitude, 0.0001)
        assertEquals(80.2500, lastLoc.longitude, 0.0001)
        assertTrue(observed.isNotEmpty())
    }

    @Test
    fun `veh_state and fused nav_state fragment cleanly over BLE MTU 23 and MTU 247 and RFCOMM and dispatch GET_VEHICLE`() {
        val vehicleState = VehicleTelemetryState(
            trackingMode = VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS,
            status = VehicleTelemetryStatus.ACTIVE,
            hasLocationPermission = true,
            isGpsAvailable = true,
            locationSource = VehicleLocationSource.REAL_GPS,
            isLocationValid = true,
            isLocationFresh = true,
            isMoving = true,
            latitude = 13.08268,
            longitude = 80.270718,
            speedMps = 12.5f,
            speedKmh = 45.0f,
            longitudinalAccelerationMps2 = 1.45f,
            bearingDegrees = 92.0f,
            horizontalAccuracyMeters = 3.5f,
            fixTimestampMs = 1_733_200_001_000L,
            monotonicSampleMs = 55_000L,
            sampleAgeMs = 120L,
            isNavigating = false,
            updateTimestampMs = 1_733_200_001_120L
        )

        val vehBytes = BleProtocolCodec.encodeVehicleStateEnvelope(
            messageId = 401,
            state = vehicleState,
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES
        )
        assertTrue("veh_state must fit within 1024 B BLE limit", vehBytes.size <= VisteonBleConstants.MAX_MESSAGE_BYTES)

        // 1. BLE fragmentation/reassembly at MTU 23 (20 B ATT) and MTU 247 (244 B ATT)
        listOf(VisteonBleConstants.DEFAULT_MTU, 247).forEach { mtu ->
            val attSize = BlePacketFramer.computeAttPayloadSize(mtu)
            val pkts = BlePacketFramer.fragment(401, vehBytes, attSize)
            assertTrue(pkts.all { it.size <= attSize })
            val reassembler = BlePacketReassembler()
            var decodedBytes: ByteArray? = null
            pkts.forEach { pkt ->
                val res = reassembler.onPacketReceived(pkt)
                if (res is BlePacketReassembler.ReassemblyResult.Complete) {
                    decodedBytes = res.payload
                }
            }
            assertArrayEquals(vehBytes, decodedBytes)
            val env = BleProtocolCodec.json.decodeFromString<BleVehicleTelemetryEnvelope>(decodedBytes!!.decodeToString())
            assertEquals(BleMessageType.VEHICLE_STATE, env.type)
            assertEquals("DASHBOARD_TRACKING_REAL_GPS", env.payload.trackingMode)
            assertEquals(12.5f, env.payload.speedMps!!, 0.01f)
            assertEquals(1.45f, env.payload.longitudinalAccelerationMps2!!, 0.01f)
            assertEquals(true, env.payload.isMoving)
        }

        // 2. Classic RFCOMM round-trip
        val rfcommFrame = RfcommFrameCodec.encodeFrame(vehBytes)
        val rfcommRes = RfcommFrameDecoder().feed(rfcommFrame)
        assertTrue(rfcommRes.errors.isEmpty())
        assertEquals(1, rfcommRes.frames.size)
        assertArrayEquals(vehBytes, rfcommRes.frames.first())

        // 3. Fused additive nav_state payload preserves backward compatibility + dynamics
        val navState = VisteonNavigationState(
            isNavigating = true,
            isSimulated = true,
            sessionId = "nav-1",
            routeId = "route-rev1",
            routeRevision = 1,
            destinationName = "Guindy",
            routeTotalDistanceMeters = 2000.0,
            routeDistanceTraveledMeters = 500.0,
            routeProgressFraction = 0.25f,
            routeDistanceRemainingMeters = 1500.0,
            currentLatitude = 13.08268,
            currentLongitude = 80.270718,
            currentBearing = 92.0f,
            currentSpeedKmh = 45.0f,
            timestampMs = 1_733_200_002_000L
        )
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(
            messageId = 402,
            state = navState,
            maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES,
            vehicle = vehicleState.copy(
                trackingMode = VehicleTrackingMode.NAVIGATING_SIMULATED,
                locationSource = VehicleLocationSource.SIMULATED,
                isNavigating = true
            )
        )
        val navEnv = BleProtocolCodec.json.decodeFromString<BleNavEnvelope>(navBytes.decodeToString())
        assertEquals(12.5f, navEnv.payload.currentSpeedMps!!, 0.01f)
        assertEquals(1.45f, navEnv.payload.longitudinalAccelerationMps2!!, 0.01f)
        assertEquals("SIMULATED", navEnv.payload.locationSource)
        assertEquals("ACTIVE", navEnv.payload.locationStatus)
        assertEquals(true, navEnv.payload.isMoving)
        assertEquals(0.25f, navEnv.payload.routeProgressFraction!!, 0.001f)

        // 4. GET_VEHICLE command dispatch
        var getVehicleCalled = 0
        val dispatcher = BleCommandDispatcher(
            navHandler = object : NavigationCommandHandler {
                override fun currentNavigationState(): VisteonNavigationState = navState
                override fun onGetVehicleRequested(): Boolean {
                    getVehicleCalled++
                    return true
                }
                override fun setMuted(muted: Boolean) = NavCommandExecutionResult(true, BleStatusCode.OK, "OK")
                override fun stopNavigation() = NavCommandExecutionResult(true, BleStatusCode.OK, "OK")
            }
        )
        val cmdRes = dispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(55, BleCommandName.GET_VEHICLE),
            isAuthorizedSource = true
        )
        assertTrue(cmdRes.ok)
        assertEquals(BleStatusCode.OK, cmdRes.code)
        assertEquals(1, getVehicleCalled)
    }

    @Test
    fun `overspeed scenario accelerates past simulated limit maintains duration and returns smoothly to normal`() {
        val route = buildTestRoute(distance = 3_000.0, duration = 240.0)
        val sim = VariableSpeedRouteSimulator(initialRoute = route)
        sim.triggerOverspeedScenario(speedLimitKmh = 60f, overspeedTargetKmh = 90f, holdDurationMs = 5_000L)

        assertEquals(SimDrivingScenario.OVERSPEED, sim.simState.value.activeScenario)
        assertEquals(60f, sim.simState.value.simulatedSpeedLimitKmh!!, 0.01f)

        var maxSpeedObservedKmh = 0f
        var sawOverspeedPhase = false
        var t = 0L
        // Run ~12 seconds across ramp + hold + smooth recovery
        repeat(48) {
            t += 250L
            val sample = sim.stepBy(250L, nowEpochMs = 100_000L + t, nowMonotonicMs = t)!!
            val kmh = sample.gpsSpeedMps!! * 3.6f
            if (kmh > maxSpeedObservedKmh) maxSpeedObservedKmh = kmh
            if (kmh > 65f) sawOverspeedPhase = true
        }
        assertTrue("Expected vehicle to accelerate smoothly above 60 km/h limit (peak=$maxSpeedObservedKmh)", sawOverspeedPhase && maxSpeedObservedKmh >= 80f)

        // Continue another 15s and confirm return to normal AUTO_PROFILE around cruising speed
        repeat(60) {
            t += 250L
            sim.stepBy(250L, nowEpochMs = 100_000L + t, nowMonotonicMs = t)
        }
        assertEquals(SimDrivingScenario.NONE, sim.simState.value.activeScenario)
        assertEquals(SimDrivingMode.AUTO_PROFILE, sim.simState.value.mode)
        assertTrue(sim.simState.value.speedKmh < 75f)
    }

    @Test
    fun `harsh braking harsh acceleration stop and go and cancellation behave deterministically without negative speed`() {
        val route = buildTestRoute(distance = 3_000.0, duration = 240.0)
        val sim = VariableSpeedRouteSimulator(initialRoute = route)

        // 1. Harsh acceleration (~ +3.5 m/s^2)
        sim.triggerHarshAccelerationScenario(accelMps2 = 3.5f, durationMs = 3_500L, targetSpeedKmh = 90f)
        var t = 0L
        var peakAccel = 0f
        repeat(8) {
            t += 250L
            val s = sim.stepBy(250L, nowEpochMs = 200_000L + t, nowMonotonicMs = t)!!
            peakAccel = maxOf(peakAccel, s.simulatedAccelerationMps2 ?: 0f)
        }
        assertTrue("Expected harsh accel near +3.5 m/s^2, observed $peakAccel", peakAccel >= 3.0f)
        assertTrue(sim.simState.value.distanceTraveledMeters > 5.0)

        // 2. Build moving speed >= 50 km/h then trigger Harsh Braking (-5.0 m/s^2)
        repeat(16) {
            t += 250L
            sim.stepBy(250L, nowEpochMs = 200_000L + t, nowMonotonicMs = t)
        }
        sim.triggerHarshBrakingScenario(decelMps2 = 5.0f, minMovingSpeedKmh = 55f)
        var minAccel = 0f
        repeat(24) {
            t += 250L
            val s = sim.stepBy(250L, nowEpochMs = 200_000L + t, nowMonotonicMs = t)!!
            assertTrue("Speed must never go negative", (s.gpsSpeedMps ?: -1f) >= 0f)
            minAccel = minOf(minAccel, s.simulatedAccelerationMps2 ?: 0f)
        }
        assertTrue("Expected harsh deceleration near -5.0 m/s^2, observed $minAccel", minAccel <= -4.5f)
        assertEquals(0f, sim.simState.value.speedKmh, 0.05f)

        // 3. Stop-and-go rolls then halts, then returnToNormalDriving & resetAllScenarios clear state cleanly
        sim.triggerStopAndGoScenario(cycleDurationMs = 15_000L)
        assertEquals(SimDrivingScenario.STOP_AND_GO, sim.simState.value.activeScenario)
        t += 250L
        sim.stepBy(250L, nowEpochMs = 200_000L + t, nowMonotonicMs = t)
        assertTrue(sim.simState.value.speedMps > 0f)

        sim.returnToNormalDriving()
        assertEquals(SimDrivingScenario.NONE, sim.simState.value.activeScenario)
        assertEquals(SimDrivingMode.AUTO_PROFILE, sim.simState.value.mode)

        sim.setSimulatedSpeedLimitKmh(80f)
        sim.resetAllScenarios()
        assertEquals(SimDrivingScenario.NONE, sim.simState.value.activeScenario)
        assertEquals(60f, sim.simState.value.simulatedSpeedLimitKmh!!, 0.01f)
        assertEquals(0f, sim.simState.value.speedMps, 0.01f)
        assertEquals(0.0, sim.simState.value.distanceTraveledMeters, 0.01)
    }

    @Test
    fun `gps loss and recovery scenario suppresses fixes transitions unavailable and recovers cleanly with speed limit wire encoding`() {
        val route = buildTestRoute(distance = 2_000.0, duration = 180.0)
        val gpsLossEvents = mutableListOf<Boolean>()
        val sim = VariableSpeedRouteSimulator(initialRoute = route)
        sim.setGpsLossListener { lost -> gpsLossEvents.add(lost) }

        var t = 0L
        // Initial driving fix
        t += 250L
        assertNotNull(sim.stepBy(250L, nowEpochMs = 300_000L + t, nowMonotonicMs = t))

        // Trigger 3s GPS loss
        sim.triggerGpsLossAndRecoveryScenario(lossDurationMs = 3_000L)
        assertTrue(sim.simState.value.isSimulatedGpsLost)
        assertEquals(listOf(true), gpsLossEvents)

        repeat(10) { // +2.5s while still lost -> no emitted sample
            t += 250L
            assertNull(sim.stepBy(250L, nowEpochMs = 300_000L + t, nowMonotonicMs = t))
        }

        // Advance past 3.0s -> recovers cleanly and emits fixes again
        repeat(4) {
            t += 250L
            sim.stepBy(250L, nowEpochMs = 300_000L + t, nowMonotonicMs = t)
        }
        assertFalse(sim.simState.value.isSimulatedGpsLost)
        assertEquals(listOf(true, false), gpsLossEvents)
        t += 250L
        assertNotNull(sim.stepBy(250L, nowEpochMs = 300_000L + t, nowMonotonicMs = t))

        // Speed limit protocol wire fields on nav_state & veh_state
        val simNav = VisteonNavigationState(
            isNavigating = true,
            isSimulated = true,
            speedLimitKmh = 60f,
            speedLimitSource = SpeedLimitSource.SIMULATED,
            isSpeedLimitValid = true,
            timestampMs = 400_000L
        )
        val simPayload = BleProtocolCodec.toNavTelemetryPayload(simNav)
        assertEquals(60f, simPayload.speedLimitKmh!!, 0.01f)
        assertEquals("SIMULATED", simPayload.speedLimitSource)
        assertEquals(true, simPayload.isSpeedLimitValid)

        val unknownVehicle = VehicleTelemetryState(
            speedLimitKmh = null,
            speedLimitSource = SpeedLimitSource.UNKNOWN,
            isSpeedLimitValid = false,
            updateTimestampMs = 400_100L
        )
        val unknownVehPayload = BleProtocolCodec.toVehicleTelemetryPayload(unknownVehicle)
        assertNull(unknownVehPayload.speedLimitKmh)
        assertEquals("UNKNOWN", unknownVehPayload.speedLimitSource)
        assertEquals(false, unknownVehPayload.isSpeedLimitValid)
    }
}
