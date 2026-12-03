package org.maplibre.navigation.android.example.visteon.location

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.maplibre.navigation.core.location.Location
import org.maplibre.navigation.core.location.engine.LocationEngine
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.navigation.core.utils.Constants
import org.maplibre.spatialk.geojson.Position
import org.maplibre.spatialk.polyline.PolylineEncoding
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.sqrt

enum class SimDrivingMode(val displayName: String) {
    AUTO_PROFILE("Auto Driving Profile"),
    MANUAL_SPEED("Manual Target Speed"),
    CRUISING("Cruise"),
    STOPPED("Stopped"),
    SCENARIO("Event Scenario")
}

enum class SimDrivingScenario(val displayName: String) {
    NONE("Normal"),
    OVERSPEED("Overspeed"),
    HARSH_BRAKING("Harsh Braking"),
    HARSH_ACCEL("Harsh Accel"),
    STOP_AND_GO("Stop & Go"),
    GPS_LOSS_RECOVERY("GPS Loss & Recovery")
}

data class VariableSimulationSnapshot(
    val mode: SimDrivingMode = SimDrivingMode.AUTO_PROFILE,
    val activeScenario: SimDrivingScenario = SimDrivingScenario.NONE,
    val phaseLabel: String = "Stationary start",
    val speedMps: Float = 0f,
    val speedKmh: Float = 0f,
    val accelerationMps2: Float = 0f,
    val targetSpeedKmh: Float = 0f,
    val simulatedSpeedLimitKmh: Float? = 60f,
    val isSimulatedGpsLost: Boolean = false,
    val distanceTraveledMeters: Double = 0.0,
    val totalRouteDistanceMeters: Double = 0.0,
    val bearingDegrees: Float = 0f,
    val hasArrived: Boolean = false
)

/**
 * Coherent, time-integrated variable-speed navigation route simulator implementing
 * MapLibre's [LocationEngine] so turn-by-turn progress, maneuver banners, TTS guidance,
 * lane indications, off-route rerouting, and arrival consume the exact same kinematic timeline.
 */
class VariableSpeedRouteSimulator(
    initialRoute: DirectionsRoute? = null,
    private val maxAccelMps2: Float = DEFAULT_MAX_ACCEL_MPS2,
    private val maxBrakeMps2: Float = DEFAULT_MAX_BRAKE_MPS2,
    private val maxSpeedMps: Float = DEFAULT_MAX_SPEED_MPS,
    private val tickIntervalMs: Long = DEFAULT_TICK_MS,
    private val sampleSink: ((RawLocationSample) -> Unit)? = null
) : LocationEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val listeners = CopyOnWriteArraySet<(Location) -> Unit>()

    private val _simState = MutableStateFlow(VariableSimulationSnapshot())
    val simState: StateFlow<VariableSimulationSnapshot> = _simState.asStateFlow()

    private data class RouteSegment(
        val startLat: Double,
        val startLon: Double,
        val endLat: Double,
        val endLon: Double,
        val startCumMeters: Double,
        val lengthMeters: Double,
        val bearingDeg: Float
    )

    private var routeSegments: List<RouteSegment> = emptyList()
    private var totalDistanceMeters: Double = 0.0
    private var distanceTraveledMeters: Double = 0.0
    private var currentSpeedMps: Float = 0f
    private var currentAccelMps2: Float = 0f
    private var currentBearingDeg: Float = 0f
    private var simElapsedMs: Long = 0L
    private var currentMode: SimDrivingMode = SimDrivingMode.AUTO_PROFILE
    private var manualTargetMps: Float = 13.89f // ~50 km/h
    private var arrived: Boolean = false
    private var pauseAppliedForMidRouteStop: Boolean = false
    private var midRouteStopRemainingMs: Long = 0L

    // Developer driving event scenario state (reuses single timeline & LocationEngine)
    private var activeScenario: SimDrivingScenario = SimDrivingScenario.NONE
    private var scenarioElapsedMs: Long = 0L
    private var scenarioDurationMs: Long = 0L
    private var scenarioTargetMps: Float = 0f
    private var scenarioAccelLimitMps2: Float = DEFAULT_MAX_ACCEL_MPS2
    private var scenarioBrakeLimitMps2: Float = DEFAULT_MAX_BRAKE_MPS2
    private var simulatedSpeedLimitKmh: Float? = DEFAULT_SIM_SPEED_LIMIT_KMH
    private var simulatedGpsLost: Boolean = false
    private var gpsLossCallback: ((Boolean) -> Unit)? = null

    fun setGpsLossListener(listener: ((Boolean) -> Unit)?) {
        gpsLossCallback = listener
    }

    @Volatile
    private var pendingOffRouteOverride: Location? = null

    @Volatile
    private var lastEmittedLocation: Location? = null

    @Volatile
    private var loopJob: Job? = null

    init {
        if (initialRoute != null) {
            assignRoute(initialRoute)
        }
    }

    @Synchronized
    fun assignRoute(route: DirectionsRoute) {
        val points = runCatching {
            PolylineEncoding.decode(route.geometry, Constants.PRECISION_6)
        }.getOrDefault(emptyList())

        val segments = buildSegments(points)
        routeSegments = segments
        totalDistanceMeters = segments.lastOrNull()?.let { it.startCumMeters + it.lengthMeters } ?: route.distance.coerceAtLeast(0.0)
        distanceTraveledMeters = 0.0
        simElapsedMs = 0L
        arrived = false
        pauseAppliedForMidRouteStop = false
        midRouteStopRemainingMs = 0L
        pendingOffRouteOverride = null
        currentBearingDeg = segments.firstOrNull()?.bearingDeg ?: 0f

        if (currentMode == SimDrivingMode.STOPPED) {
            currentSpeedMps = 0f
            currentAccelMps2 = 0f
        }
        val startSample = buildCurrentSample(nowEpochMs = System.currentTimeMillis(), nowMonoMs = 0L)
        if (startSample != null) {
            lastEmittedLocation = toMapLibreLocation(startSample)
        }
        publishSimSnapshot(resolveAutoPhaseLabel())
    }

    @Synchronized
    fun setAutoDrivingProfile() {
        clearScenarioStateLocked()
        currentMode = SimDrivingMode.AUTO_PROFILE
        publishSimSnapshot(resolveAutoPhaseLabel())
    }

    @Synchronized
    fun setSimulatedSpeedLimitKmh(limitKmh: Float?) {
        simulatedSpeedLimitKmh = limitKmh?.takeIf { it.isFinite() && it > 0f }?.coerceIn(20f, 140f)
        publishSimSnapshot(resolveAutoPhaseLabel())
    }

    @Synchronized
    fun triggerOverspeedScenario(
        speedLimitKmh: Float = simulatedSpeedLimitKmh ?: DEFAULT_SIM_SPEED_LIMIT_KMH,
        overspeedTargetKmh: Float = maxOf(speedLimitKmh + 25f, DEFAULT_OVERSPEED_TARGET_KMH),
        holdDurationMs: Long = DEFAULT_OVERSPEED_HOLD_MS
    ) {
        val cleanLimit = speedLimitKmh.coerceIn(20f, 130f)
        val cleanTarget = overspeedTargetKmh.coerceIn(cleanLimit + 5f, 135f)
        clearScenarioStateLocked()
        simulatedSpeedLimitKmh = cleanLimit
        currentMode = SimDrivingMode.SCENARIO
        activeScenario = SimDrivingScenario.OVERSPEED
        scenarioElapsedMs = 0L
        scenarioDurationMs = holdDurationMs.coerceIn(1_000L, 30_000L)
        scenarioTargetMps = cleanTarget / 3.6f
        manualTargetMps = scenarioTargetMps
        scenarioAccelLimitMps2 = 3.0f
        scenarioBrakeLimitMps2 = DEFAULT_MAX_BRAKE_MPS2
        publishSimSnapshot("Overspeed -> ${cleanTarget.toInt()} km/h (limit ${cleanLimit.toInt()})")
    }

    @Synchronized
    fun triggerHarshBrakingScenario(
        decelMps2: Float = 5.0f,
        minMovingSpeedKmh: Float = 55f
    ) {
        clearScenarioStateLocked()
        currentMode = SimDrivingMode.SCENARIO
        activeScenario = SimDrivingScenario.HARSH_BRAKING
        scenarioElapsedMs = 0L
        scenarioDurationMs = 5_000L
        scenarioTargetMps = (minMovingSpeedKmh / 3.6f).coerceIn(10f, maxSpeedMps)
        scenarioAccelLimitMps2 = 3.2f
        scenarioBrakeLimitMps2 = decelMps2.coerceIn(3.5f, 9.0f)
        manualTargetMps = if (currentSpeedMps >= 9.0f) 0f else scenarioTargetMps
        publishSimSnapshot("Harsh Braking (-${String.format(java.util.Locale.US, "%.1f", scenarioBrakeLimitMps2)} m/s²)")
    }

    @Synchronized
    fun triggerHarshAccelerationScenario(
        accelMps2: Float = 3.5f,
        durationMs: Long = 4_000L,
        targetSpeedKmh: Float = 105f
    ) {
        clearScenarioStateLocked()
        currentMode = SimDrivingMode.SCENARIO
        activeScenario = SimDrivingScenario.HARSH_ACCEL
        scenarioElapsedMs = 0L
        scenarioDurationMs = durationMs.coerceIn(1_000L, 10_000L)
        scenarioTargetMps = (targetSpeedKmh / 3.6f).coerceIn(12f, maxSpeedMps)
        manualTargetMps = scenarioTargetMps
        scenarioAccelLimitMps2 = accelMps2.coerceIn(2.8f, 6.0f)
        scenarioBrakeLimitMps2 = DEFAULT_MAX_BRAKE_MPS2
        publishSimSnapshot("Harsh Accel (+${String.format(java.util.Locale.US, "%.1f", scenarioAccelLimitMps2)} m/s²)")
    }

    @Synchronized
    fun triggerStopAndGoScenario(cycleDurationMs: Long = 20_000L) {
        clearScenarioStateLocked()
        currentMode = SimDrivingMode.SCENARIO
        activeScenario = SimDrivingScenario.STOP_AND_GO
        scenarioElapsedMs = 0L
        scenarioDurationMs = cycleDurationMs.coerceIn(8_000L, 60_000L)
        scenarioAccelLimitMps2 = DEFAULT_MAX_ACCEL_MPS2
        scenarioBrakeLimitMps2 = DEFAULT_MAX_BRAKE_MPS2
        publishSimSnapshot("Stop & Go traffic cycle")
    }

    @Synchronized
    fun triggerGpsLossAndRecoveryScenario(lossDurationMs: Long = 6_000L) {
        clearScenarioStateLocked()
        currentMode = SimDrivingMode.SCENARIO
        activeScenario = SimDrivingScenario.GPS_LOSS_RECOVERY
        scenarioElapsedMs = 0L
        scenarioDurationMs = lossDurationMs.coerceIn(1_500L, 20_000L)
        setSimulatedGpsLostLocked(true)
        publishSimSnapshot("Simulated GPS Lost (recovering in ${scenarioDurationMs / 1000}s)")
    }

    @Synchronized
    fun returnToNormalDriving() {
        clearScenarioStateLocked()
        currentMode = SimDrivingMode.AUTO_PROFILE
        publishSimSnapshot(resolveAutoPhaseLabel())
    }

    @Synchronized
    fun resetAllScenarios() {
        clearScenarioStateLocked()
        simulatedSpeedLimitKmh = DEFAULT_SIM_SPEED_LIMIT_KMH
        resetSimulation()
    }

    private fun clearScenarioStateLocked() {
        activeScenario = SimDrivingScenario.NONE
        scenarioElapsedMs = 0L
        scenarioDurationMs = 0L
        scenarioAccelLimitMps2 = maxAccelMps2
        scenarioBrakeLimitMps2 = maxBrakeMps2
        setSimulatedGpsLostLocked(false)
    }

    private fun setSimulatedGpsLostLocked(lost: Boolean) {
        if (simulatedGpsLost != lost) {
            simulatedGpsLost = lost
            gpsLossCallback?.invoke(lost)
        }
    }

    @Synchronized
    fun setManualTargetSpeedKmh(targetKmh: Float) {
        val clampedMps = (targetKmh.coerceIn(0f, maxSpeedMps * 3.6f)) / 3.6f
        manualTargetMps = clampedMps
        currentMode = if (clampedMps <= 0.05f) SimDrivingMode.STOPPED else SimDrivingMode.MANUAL_SPEED
        publishSimSnapshot(if (currentMode == SimDrivingMode.STOPPED) "Stopped" else "Target ${targetKmh.toInt()} km/h")
    }

    @Synchronized
    fun accelerateBy(deltaKmh: Float = 15f) {
        val currentTargetKmh = when (currentMode) {
            SimDrivingMode.AUTO_PROFILE -> (currentSpeedMps * 3.6f)
            SimDrivingMode.STOPPED -> 0f
            else -> manualTargetMps * 3.6f
        }
        val nextKmh = (currentTargetKmh + deltaKmh).coerceIn(10f, maxSpeedMps * 3.6f)
        manualTargetMps = nextKmh / 3.6f
        currentMode = SimDrivingMode.MANUAL_SPEED
        publishSimSnapshot("Accelerating -> ${nextKmh.toInt()} km/h")
    }

    @Synchronized
    fun brakeBy(deltaKmh: Float = 15f) {
        val baseKmh = when (currentMode) {
            SimDrivingMode.AUTO_PROFILE -> (currentSpeedMps * 3.6f)
            else -> manualTargetMps * 3.6f
        }
        val nextKmh = (baseKmh - deltaKmh).coerceAtLeast(0f)
        manualTargetMps = nextKmh / 3.6f
        currentMode = if (nextKmh <= 1f) SimDrivingMode.STOPPED else SimDrivingMode.MANUAL_SPEED
        publishSimSnapshot(if (currentMode == SimDrivingMode.STOPPED) "Braking to stop" else "Braking -> ${nextKmh.toInt()} km/h")
    }

    @Synchronized
    fun cruiseAtCurrentSpeed() {
        val speedToHold = if (currentSpeedMps >= 2.0f) currentSpeedMps else 11.11f // 40 km/h if nearly stopped
        manualTargetMps = speedToHold.coerceAtMost(maxSpeedMps)
        currentMode = SimDrivingMode.CRUISING
        publishSimSnapshot("Cruising ${(manualTargetMps * 3.6f).toInt()} km/h")
    }

    @Synchronized
    fun stopVehicle() {
        manualTargetMps = 0f
        currentMode = SimDrivingMode.STOPPED
        publishSimSnapshot("Stopping")
    }

    @Synchronized
    fun resetSimulation() {
        distanceTraveledMeters = 0.0
        currentSpeedMps = 0f
        currentAccelMps2 = 0f
        simElapsedMs = 0L
        arrived = false
        pauseAppliedForMidRouteStop = false
        midRouteStopRemainingMs = 0L
        pendingOffRouteOverride = null
        clearScenarioStateLocked()
        currentMode = SimDrivingMode.AUTO_PROFILE
        currentBearingDeg = routeSegments.firstOrNull()?.bearingDeg ?: 0f
        publishSimSnapshot("Stationary start")
    }

    fun triggerOffRouteOverride(location: Location) {
        pendingOffRouteOverride = location
        lastEmittedLocation = location
        listeners.forEach { it.invoke(location) }
    }

    /**
     * Advances simulation physics deterministically by [dtMs] milliseconds.
     * Used by both the live coroutine ticker and JVM unit tests.
     */
    @Synchronized
    fun stepBy(
        dtMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
        nowMonotonicMs: Long = simElapsedMs + dtMs
    ): RawLocationSample? {
        if (dtMs <= 0L || routeSegments.isEmpty()) return null
        val dtSec = (dtMs.coerceAtMost(1000L)) / 1000f
        simElapsedMs += dtMs

        val remaining = (totalDistanceMeters - distanceTraveledMeters).coerceAtLeast(0.0)
        if (remaining <= 0.5 && totalDistanceMeters > 0.0) {
            arrived = true
            distanceTraveledMeters = totalDistanceMeters
            currentSpeedMps = 0f
            currentAccelMps2 = 0f
            val finalSample = buildCurrentSample(nowEpochMs, nowMonotonicMs)
            publishSimSnapshot("Arrived")
            return finalSample
        }

        val (targetMps, phaseLabel) = resolveDesiredSpeedAndPhase(dtMs, remaining)
        val desiredDelta = targetMps - currentSpeedMps
        val accelLimit = if (currentMode == SimDrivingMode.SCENARIO) {
            if (desiredDelta >= 0f) scenarioAccelLimitMps2 else scenarioBrakeLimitMps2
        } else {
            if (desiredDelta >= 0f) maxAccelMps2 else maxBrakeMps2
        }
        val maxStepDelta = accelLimit * dtSec

        val actualDelta = desiredDelta.coerceIn(-maxStepDelta, maxStepDelta)
        val effectiveCapMps = maxOf(maxSpeedMps, scenarioTargetMps)
        val nextSpeed = (currentSpeedMps + actualDelta).coerceIn(0f, effectiveCapMps)
        val actualAccel = if (dtSec > 0f) (nextSpeed - currentSpeedMps) / dtSec else 0f

        // Trapezoidal integration so traveled distance matches speed timeline exactly
        val avgSpeed = (currentSpeedMps + nextSpeed) * 0.5f
        val stepDist = (avgSpeed * dtSec).toDouble().coerceAtMost(remaining)
        distanceTraveledMeters = (distanceTraveledMeters + stepDist).coerceIn(0.0, totalDistanceMeters)
        currentSpeedMps = if (arrived || (totalDistanceMeters - distanceTraveledMeters) <= 0.25) 0f else nextSpeed.coerceAtLeast(0f)
        currentAccelMps2 = if (currentSpeedMps == 0f && targetMps == 0f && abs(actualAccel) < 0.05f) 0f else actualAccel
        if (totalDistanceMeters > 0.0 && (totalDistanceMeters - distanceTraveledMeters) <= 0.25) {
            arrived = true
            currentSpeedMps = 0f
            currentAccelMps2 = 0f
        }

        if (simulatedGpsLost) {
            publishSimSnapshot(phaseLabel)
            return null
        }

        val sample = buildCurrentSample(nowEpochMs, nowMonotonicMs)
        publishSimSnapshot(if (arrived) "Arrived" else phaseLabel)
        if (sample != null) {
            sampleSink?.invoke(sample)
        }
        return sample
    }

    private fun resolveDesiredSpeedAndPhase(dtMs: Long, remainingMeters: Double): Pair<Float, String> {
        if (arrived) return 0f to "Arrived"

        // Smooth arrival braking curve based on comfortable braking (v = sqrt(2 * a_comfort * dist))
        val arrivalStopSpeedCap = sqrt(2.0 * 1.8 * remainingMeters).toFloat()

        if (currentMode == SimDrivingMode.SCENARIO) {
            return resolveScenarioTargetAndPhase(dtMs, arrivalStopSpeedCap)
        }

        if (currentMode != SimDrivingMode.AUTO_PROFILE) {
            val baseTarget = if (currentMode == SimDrivingMode.STOPPED) 0f else manualTargetMps
            val capped = minOf(baseTarget, arrivalStopSpeedCap)
            val label = when {
                currentMode == SimDrivingMode.STOPPED -> "Stopped"
                capped < baseTarget -> "Approaching destination"
                currentMode == SimDrivingMode.CRUISING -> "Cruising ${(baseTarget * 3.6f).toInt()} km/h"
                else -> "Target ${(baseTarget * 3.6f).toInt()} km/h"
            }
            return capped to label
        }

        val progress = if (totalDistanceMeters > 0.0) (distanceTraveledMeters / totalDistanceMeters).toFloat() else 0f

        // Mid-route temporary intersection stop around 55%-65% if route is long enough (> 300 m)
        if (!pauseAppliedForMidRouteStop && totalDistanceMeters > 300.0 && progress >= 0.58f) {
            if (midRouteStopRemainingMs <= 0L) {
                midRouteStopRemainingMs = 2_500L
            }
        }
        if (midRouteStopRemainingMs > 0L && !pauseAppliedForMidRouteStop) {
            if (currentSpeedMps <= 0.2f) {
                midRouteStopRemainingMs = (midRouteStopRemainingMs - dtMs).coerceAtLeast(0L)
                if (midRouteStopRemainingMs == 0L) {
                    pauseAppliedForMidRouteStop = true
                }
            }
            return 0f to if (currentSpeedMps > 0.2f) "Braking for temporary stop" else "Temporary stop"
        }

        val tSec = simElapsedMs / 1000f
        val (profileSpeedMps, profileLabel) = when {
            tSec < 1.5f -> 0f to "Stationary start"
            tSec < 7.5f -> 11.5f to "Gradual acceleration"
            progress < 0.35f -> 12.5f to "Cruising"
            progress < 0.52f -> 17.5f to "Moderate acceleration"
            !pauseAppliedForMidRouteStop && progress < 0.58f -> 8.0f to "Decelerating"
            progress < 0.80f -> 15.0f to "Resumed cruising"
            else -> 9.0f to "Approaching destination"
        }

        val finalTarget = minOf(profileSpeedMps, arrivalStopSpeedCap)
        val finalLabel = if (arrivalStopSpeedCap < profileSpeedMps) "Final braking" else profileLabel
        return finalTarget to finalLabel
    }

    private fun resolveScenarioTargetAndPhase(dtMs: Long, arrivalStopSpeedCap: Float): Pair<Float, String> {
        scenarioElapsedMs += dtMs
        return when (activeScenario) {
            SimDrivingScenario.NONE -> {
                currentMode = SimDrivingMode.AUTO_PROFILE
                11.5f to "Normal driving"
            }

            SimDrivingScenario.OVERSPEED -> {
                val reachedTarget = currentSpeedMps >= scenarioTargetMps - 0.5f
                if (!reachedTarget && scenarioElapsedMs < 10_000L) {
                    minOf(scenarioTargetMps, arrivalStopSpeedCap) to
                        "Overspeed accel -> ${(scenarioTargetMps * 3.6f).toInt()} km/h"
                } else {
                    val holdRemaining = scenarioDurationMs - scenarioElapsedMs
                    if (holdRemaining > 0L && arrivalStopSpeedCap >= scenarioTargetMps) {
                        scenarioTargetMps to "Overspeeding (${(currentSpeedMps * 3.6f).toInt()} / ${(simulatedSpeedLimitKmh ?: 60f).toInt()} km/h)"
                    } else {
                        clearScenarioStateLocked()
                        currentMode = SimDrivingMode.AUTO_PROFILE
                        minOf(12.5f, arrivalStopSpeedCap) to "Returning to normal driving"
                    }
                }
            }

            SimDrivingScenario.HARSH_BRAKING -> {
                if (manualTargetMps > 0.5f && currentSpeedMps < manualTargetMps - 0.5f && scenarioElapsedMs < 4_500L) {
                    minOf(manualTargetMps, arrivalStopSpeedCap) to "Building speed before harsh brake"
                } else {
                    manualTargetMps = 0f
                    if (currentSpeedMps > 0.1f) {
                        0f to "Harsh braking (-${String.format(java.util.Locale.US, "%.1f", scenarioBrakeLimitMps2)} m/s²)"
                    } else {
                        0f to "Stopped after harsh brake"
                    }
                }
            }

            SimDrivingScenario.HARSH_ACCEL -> {
                if (scenarioElapsedMs <= scenarioDurationMs && arrivalStopSpeedCap > 2.0f) {
                    minOf(scenarioTargetMps, arrivalStopSpeedCap) to
                        "Harsh accel (+${String.format(java.util.Locale.US, "%.1f", scenarioAccelLimitMps2)} m/s²)"
                } else {
                    clearScenarioStateLocked()
                    currentMode = SimDrivingMode.AUTO_PROFILE
                    minOf(13.5f, arrivalStopSpeedCap) to "Normal cruise after harsh accel"
                }
            }

            SimDrivingScenario.STOP_AND_GO -> {
                val cyclePos = scenarioElapsedMs % 7_000L
                if (scenarioElapsedMs > scenarioDurationMs) {
                    clearScenarioStateLocked()
                    currentMode = SimDrivingMode.AUTO_PROFILE
                    minOf(12.5f, arrivalStopSpeedCap) to "Resumed normal driving"
                } else if (cyclePos < 4_000L) {
                    minOf(9.5f, arrivalStopSpeedCap) to "Stop & Go: Rolling (34 km/h)"
                } else {
                    0f to "Stop & Go: Halted"
                }
            }

            SimDrivingScenario.GPS_LOSS_RECOVERY -> {
                if (scenarioElapsedMs < scenarioDurationMs) {
                    minOf(12.5f, arrivalStopSpeedCap) to "GPS Lost (${((scenarioDurationMs - scenarioElapsedMs) / 1000L) + 1}s)"
                } else {
                    clearScenarioStateLocked()
                    currentMode = SimDrivingMode.AUTO_PROFILE
                    minOf(12.5f, arrivalStopSpeedCap) to "GPS Recovered"
                }
            }
        }
    }

    private fun resolveAutoPhaseLabel(): String = when (currentMode) {
        SimDrivingMode.AUTO_PROFILE -> if (simElapsedMs == 0L) "Stationary start" else "Auto profile"
        SimDrivingMode.MANUAL_SPEED -> "Target ${(manualTargetMps * 3.6f).toInt()} km/h"
        SimDrivingMode.CRUISING -> "Cruising ${(manualTargetMps * 3.6f).toInt()} km/h"
        SimDrivingMode.STOPPED -> "Stopped"
        SimDrivingMode.SCENARIO -> activeScenario.displayName
    }

    override fun listenToLocation(request: LocationEngine.Request): Flow<Location> = callbackFlow {
        val listener: (Location) -> Unit = { loc -> trySend(loc) }
        listeners.add(listener)
        lastEmittedLocation?.let { trySend(it) }
        ensureLoopRunning()

        awaitClose {
            listeners.remove(listener)
            if (listeners.isEmpty()) {
                loopJob?.cancel()
                loopJob = null
            }
        }
    }

    override suspend fun getLastLocation(): Location? = lastEmittedLocation

    fun stopSimulationLoop() {
        loopJob?.cancel()
        loopJob = null
        listeners.clear()
    }

    private fun ensureLoopRunning() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            var lastMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
            while (isActive && listeners.isNotEmpty()) {
                delay(tickIntervalMs)
                val nowMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
                val nowEpoch = System.currentTimeMillis()
                val dt = (nowMono - lastMono).coerceIn(50L, 1000L)
                lastMono = nowMono

                val overrideLoc = pendingOffRouteOverride
                if (overrideLoc != null) {
                    pendingOffRouteOverride = null
                    lastEmittedLocation = overrideLoc
                    listeners.forEach { it.invoke(overrideLoc) }
                    continue
                }

                val sample = stepBy(dt, nowEpochMs = nowEpoch, nowMonotonicMs = nowMono)
                if (sample != null) {
                    val mlLoc = toMapLibreLocation(sample)
                    lastEmittedLocation = mlLoc
                    listeners.forEach { it.invoke(mlLoc) }
                }
            }
        }
    }

    private fun buildCurrentSample(nowEpochMs: Long, nowMonoMs: Long): RawLocationSample? {
        val (lat, lon, brg) = interpolateAlongRoute(distanceTraveledMeters) ?: return null
        currentBearingDeg = brg
        return RawLocationSample(
            latitude = lat,
            longitude = lon,
            altitudeMeters = 0.0,
            bearingDegrees = brg,
            gpsSpeedMps = currentSpeedMps,
            horizontalAccuracyMeters = 3.5f,
            speedAccuracyMps = 0.2f,
            bearingAccuracyDegrees = 2.0f,
            fixTimestampMs = nowEpochMs,
            monotonicElapsedMs = nowMonoMs,
            source = VehicleLocationSource.SIMULATED,
            simulatedAccelerationMps2 = currentAccelMps2
        )
    }

    private fun interpolateAlongRoute(distanceMeters: Double): Triple<Double, Double, Float>? {
        val segs = routeSegments
        if (segs.isEmpty()) return null
        val target = distanceMeters.coerceIn(0.0, totalDistanceMeters)
        val seg = segs.firstOrNull { target <= it.startCumMeters + it.lengthMeters } ?: segs.last()
        val frac = if (seg.lengthMeters > 0.0) {
            ((target - seg.startCumMeters) / seg.lengthMeters).coerceIn(0.0, 1.0)
        } else 0.0
        val lat = seg.startLat + (seg.endLat - seg.startLat) * frac
        val lon = seg.startLon + (seg.endLon - seg.startLon) * frac
        return Triple(lat, lon, seg.bearingDeg)
    }

    private fun toMapLibreLocation(sample: RawLocationSample): Location {
        return Location(
            latitude = sample.latitude,
            longitude = sample.longitude,
            accuracyMeters = sample.horizontalAccuracyMeters,
            altitude = sample.altitudeMeters,
            speedMetersPerSeconds = sample.gpsSpeedMps,
            bearing = sample.bearingDegrees,
            timeMilliseconds = sample.fixTimestampMs,
            provider = PROVIDER_NAME
        )
    }

    private fun buildSegments(points: List<Position>): List<RouteSegment> {
        if (points.size < 2) return emptyList()
        val result = ArrayList<RouteSegment>(points.size - 1)
        var cum = 0.0
        for (i in 0 until points.lastIndex) {
            val p1 = points[i]
            val p2 = points[i + 1]
            val len = VehicleGeoMath.haversineMeters(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
            if (len > 0.05) {
                val brg = VehicleGeoMath.bearingDegrees(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                result.add(RouteSegment(p1.latitude, p1.longitude, p2.latitude, p2.longitude, cum, len, brg))
                cum += len
            }
        }
        return result
    }

    private fun publishSimSnapshot(phaseLabel: String) {
        _simState.value = VariableSimulationSnapshot(
            mode = currentMode,
            activeScenario = activeScenario,
            phaseLabel = phaseLabel,
            speedMps = currentSpeedMps,
            speedKmh = currentSpeedMps * 3.6f,
            accelerationMps2 = currentAccelMps2,
            targetSpeedKmh = manualTargetMps * 3.6f,
            simulatedSpeedLimitKmh = simulatedSpeedLimitKmh,
            isSimulatedGpsLost = simulatedGpsLost,
            distanceTraveledMeters = distanceTraveledMeters,
            totalRouteDistanceMeters = totalDistanceMeters,
            bearingDegrees = currentBearingDeg,
            hasArrived = arrived
        )
    }

    companion object {
        const val PROVIDER_NAME = "VisteonVarSim"
        const val DEFAULT_MAX_ACCEL_MPS2 = 2.6f
        const val DEFAULT_MAX_BRAKE_MPS2 = 4.2f
        const val DEFAULT_MAX_SPEED_MPS = 36.11f // 130 km/h
        const val DEFAULT_TICK_MS = 250L // ~4 Hz smooth dashboard animation
        const val DEFAULT_SIM_SPEED_LIMIT_KMH = 60f
        const val DEFAULT_OVERSPEED_TARGET_KMH = 90f
        const val DEFAULT_OVERSPEED_HOLD_MS = 5_000L
    }
}
