package org.maplibre.navigation.android.example.visteon.location

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class VehicleLocationSource(val wireValue: String) {
    NONE("NONE"),
    REAL_GPS("REAL_GPS"),
    SIMULATED("SIMULATED")
}

enum class VehicleTrackingMode(val wireValue: String) {
    IDLE("IDLE"),
    NAVIGATING_REAL_GPS("NAVIGATING_REAL_GPS"),
    NAVIGATING_SIMULATED("NAVIGATING_SIMULATED"),
    DASHBOARD_TRACKING_REAL_GPS("DASHBOARD_TRACKING_REAL_GPS")
}

enum class VehicleTelemetryStatus(val wireValue: String) {
    UNAVAILABLE("UNAVAILABLE"),
    NO_PERMISSION("NO_PERMISSION"),
    ACTIVE("ACTIVE"),
    STALE("STALE")
}

enum class SpeedLimitSource(val wireValue: String) {
    UNKNOWN("UNKNOWN"),
    ROUTE_ANNOTATION("ROUTE_ANNOTATION"),
    SIMULATED("SIMULATED")
}

data class RawLocationSample(
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    val bearingDegrees: Float? = null,
    val gpsSpeedMps: Float? = null,
    val horizontalAccuracyMeters: Float? = null,
    val speedAccuracyMps: Float? = null,
    val bearingAccuracyDegrees: Float? = null,
    val fixTimestampMs: Long,
    val monotonicElapsedMs: Long,
    val source: VehicleLocationSource,
    /** Set only by [VariableSpeedRouteSimulator]; real GPS computes longitudinal acceleration dynamically. */
    val simulatedAccelerationMps2: Float? = null
)

data class VehicleTelemetryState(
    val trackingMode: VehicleTrackingMode = VehicleTrackingMode.IDLE,
    val status: VehicleTelemetryStatus = VehicleTelemetryStatus.UNAVAILABLE,
    val hasLocationPermission: Boolean = false,
    val isGpsAvailable: Boolean = false,
    val locationSource: VehicleLocationSource = VehicleLocationSource.NONE,
    val isLocationValid: Boolean = false,
    val isLocationFresh: Boolean = false,
    val isMoving: Boolean? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val speedMps: Float? = null,
    val speedKmh: Float? = null,
    val longitudinalAccelerationMps2: Float? = null,
    val bearingDegrees: Float? = null,
    val horizontalAccuracyMeters: Float? = null,
    val speedAccuracyMps: Float? = null,
    val bearingAccuracyDegrees: Float? = null,
    val fixTimestampMs: Long? = null,
    val monotonicSampleMs: Long? = null,
    val sampleAgeMs: Long? = null,
    val isNavigating: Boolean = false,
    val sessionId: String? = null,
    val routeId: String? = null,
    val routeRevision: Int = 0,
    val routeTotalDistanceMeters: Double? = null,
    val routeDistanceTraveledMeters: Double? = null,
    val routeDistanceRemainingMeters: Double? = null,
    val routeProgressFraction: Float? = null,
    val speedLimitKmh: Float? = null,
    val speedLimitSource: SpeedLimitSource = SpeedLimitSource.UNKNOWN,
    val isSpeedLimitValid: Boolean = false,
    val updateTimestampMs: Long = System.currentTimeMillis()
)

object VehicleGeoMath {
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun isValidCoordinate(latitude: Double, longitude: Double): Boolean {
        if (!latitude.isFinite() || !longitude.isFinite()) return false
        return latitude in -90.0..90.0 && longitude in -180.0..180.0
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val rLat1 = lat1 * PI / 180.0
        val rLat2 = lat2 * PI / 180.0
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val sinDLat = sin(dLat / 2.0)
        val sinDLon = sin(dLon / 2.0)
        val a = sinDLat * sinDLat + cos(rLat1) * cos(rLat2) * sinDLon * sinDLon
        val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        return EARTH_RADIUS_M * c
    }

    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val rLat1 = lat1 * PI / 180.0
        val rLat2 = lat2 * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val y = sin(dLon) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLon)
        val brg = (atan2(y, x) * 180.0 / PI + 360.0) % 360.0
        return brg.toFloat()
    }

    fun normalizeBearing(bearing: Float?): Float? {
        if (bearing == null || !bearing.isFinite()) return null
        val wrapped = ((bearing % 360f) + 360f) % 360f
        return wrapped
    }
}

/**
 * Stateful, deterministic processor converting raw real GPS or simulated samples into
 * validated [VehicleTelemetryState] with conservative speed fallback, stationary drift
 * suppression, filtered GPS-derived longitudinal acceleration, and staleness tracking.
 */
class VehicleDynamicsProcessor(
    private val staleThresholdMs: Long = DEFAULT_STALE_THRESHOLD_MS
) {
    private var currentState: VehicleTelemetryState = VehicleTelemetryState()
    private var prevSample: RawLocationSample? = null
    private var prevValidSpeedMps: Float? = null
    private var filteredSpeedMps: Float? = null
    private var filteredAccelMps2: Float? = null
    private var prevFixTimestampMs: Long? = null

    @Synchronized
    fun currentState(): VehicleTelemetryState = currentState

    @Synchronized
    fun updateContext(
        trackingMode: VehicleTrackingMode,
        hasLocationPermission: Boolean,
        isGpsAvailable: Boolean,
        isNavigating: Boolean,
        sessionId: String? = currentState.sessionId,
        routeId: String? = currentState.routeId,
        routeRevision: Int = currentState.routeRevision,
        routeTotalDistanceMeters: Double? = currentState.routeTotalDistanceMeters,
        routeDistanceTraveledMeters: Double? = currentState.routeDistanceTraveledMeters,
        routeDistanceRemainingMeters: Double? = currentState.routeDistanceRemainingMeters,
        routeProgressFraction: Float? = currentState.routeProgressFraction,
        speedLimitKmh: Float? = currentState.speedLimitKmh,
        speedLimitSource: SpeedLimitSource = currentState.speedLimitSource,
        isSpeedLimitValid: Boolean = currentState.isSpeedLimitValid,
        forceGpsUnavailable: Boolean = false,
        nowEpochMs: Long = System.currentTimeMillis()
    ): VehicleTelemetryState {
        val modeChanged = trackingMode != currentState.trackingMode
        if (modeChanged && trackingMode == VehicleTrackingMode.IDLE) {
            resetKinematics()
        }

        val resolvedStatus = when {
            !hasLocationPermission && trackingMode != VehicleTrackingMode.NAVIGATING_SIMULATED ->
                VehicleTelemetryStatus.NO_PERMISSION
            forceGpsUnavailable ->
                VehicleTelemetryStatus.UNAVAILABLE
            !isGpsAvailable && trackingMode != VehicleTrackingMode.NAVIGATING_SIMULATED && currentState.latitude == null ->
                VehicleTelemetryStatus.UNAVAILABLE
            trackingMode == VehicleTrackingMode.IDLE ->
                VehicleTelemetryStatus.UNAVAILABLE
            currentState.status == VehicleTelemetryStatus.STALE ->
                VehicleTelemetryStatus.STALE
            currentState.isLocationValid ->
                VehicleTelemetryStatus.ACTIVE
            else ->
                VehicleTelemetryStatus.UNAVAILABLE
        }

        currentState = currentState.copy(
            trackingMode = trackingMode,
            status = resolvedStatus,
            hasLocationPermission = hasLocationPermission,
            isGpsAvailable = isGpsAvailable && !forceGpsUnavailable,
            locationSource = when (trackingMode) {
                VehicleTrackingMode.IDLE -> VehicleLocationSource.NONE
                VehicleTrackingMode.NAVIGATING_SIMULATED -> VehicleLocationSource.SIMULATED
                else -> currentState.locationSource.takeIf { it != VehicleLocationSource.NONE } ?: VehicleLocationSource.REAL_GPS
            },
            isNavigating = isNavigating,
            sessionId = if (isNavigating) sessionId else null,
            routeId = if (isNavigating) routeId else null,
            routeRevision = if (isNavigating) routeRevision else 0,
            routeTotalDistanceMeters = if (isNavigating) routeTotalDistanceMeters else null,
            routeDistanceTraveledMeters = if (isNavigating) routeDistanceTraveledMeters else null,
            routeDistanceRemainingMeters = if (isNavigating) routeDistanceRemainingMeters else null,
            routeProgressFraction = if (isNavigating) routeProgressFraction else null,
            speedLimitKmh = if (isNavigating) speedLimitKmh else null,
            speedLimitSource = if (isNavigating) speedLimitSource else SpeedLimitSource.UNKNOWN,
            isSpeedLimitValid = if (isNavigating) isSpeedLimitValid else false,
            updateTimestampMs = nowEpochMs
        )
        if (trackingMode == VehicleTrackingMode.IDLE) {
            currentState = currentState.copy(
                isLocationValid = false,
                isLocationFresh = false,
                isMoving = null,
                latitude = null,
                longitude = null,
                speedMps = null,
                speedKmh = null,
                longitudinalAccelerationMps2 = null,
                bearingDegrees = null,
                horizontalAccuracyMeters = null,
                speedAccuracyMps = null,
                bearingAccuracyDegrees = null,
                fixTimestampMs = null,
                monotonicSampleMs = null,
                sampleAgeMs = null
            )
        }
        return currentState
    }

    @Synchronized
    fun onLocationSample(sample: RawLocationSample): VehicleTelemetryState {
        if (!VehicleGeoMath.isValidCoordinate(sample.latitude, sample.longitude)) {
            return currentState
        }
        val cleanHorizAcc = sample.horizontalAccuracyMeters?.takeIf { it.isFinite() && it >= 0f && it <= MAX_PLAUSIBLE_ACCURACY_M }
        val cleanSpeedAcc = sample.speedAccuracyMps?.takeIf { it.isFinite() && it >= 0f }
        val cleanBearingAcc = sample.bearingAccuracyDegrees?.takeIf { it.isFinite() && it >= 0f }

        val previous = prevSample
        // Reject out-of-order or exact duplicate monotonic/fix timestamps for same source
        if (previous != null && previous.source == sample.source) {
            if (sample.monotonicElapsedMs < previous.monotonicElapsedMs) {
                return currentState
            }
            if (sample.monotonicElapsedMs == previous.monotonicElapsedMs &&
                sample.fixTimestampMs <= (prevFixTimestampMs ?: Long.MIN_VALUE)
            ) {
                return currentState
            }
        }

        val sourceSwitched = previous != null && previous.source != sample.source
        if (sourceSwitched || currentState.status == VehicleTelemetryStatus.STALE) {
            // Do not differentiate across a source switch or stale gap
            prevValidSpeedMps = null
            filteredSpeedMps = null
            filteredAccelMps2 = null
        }

        val dtMs = if (previous != null && !sourceSwitched) {
            sample.monotonicElapsedMs - previous.monotonicElapsedMs
        } else {
            -1L
        }

        val rawValidGpsSpeed = sample.gpsSpeedMps?.takeIf {
            it.isFinite() && it >= 0f && it <= MAX_PLAUSIBLE_SPEED_MPS
        }

        val resolvedSpeedMps: Float? = if (sample.source == VehicleLocationSource.SIMULATED) {
            rawValidGpsSpeed?.coerceAtLeast(0f)
        } else {
            resolveRealGpsSpeed(sample, previous, dtMs, rawValidGpsSpeed, cleanHorizAcc)
        }

        val smoothedSpeedMps = if (resolvedSpeedMps != null) {
            if (sample.source == VehicleLocationSource.SIMULATED) {
                resolvedSpeedMps
            } else {
                val prevSmooth = filteredSpeedMps
                val nextSmooth = if (prevSmooth == null) {
                    resolvedSpeedMps
                } else {
                    SPEED_EMA_ALPHA * resolvedSpeedMps + (1f - SPEED_EMA_ALPHA) * prevSmooth
                }
                if (nextSmooth < STATIONARY_SPEED_SNAP_MPS && (rawValidGpsSpeed ?: 0f) < STATIONARY_SPEED_SNAP_MPS) 0f else nextSmooth
            }
        } else {
            null
        }

        val accelMps2: Float? = if (sample.source == VehicleLocationSource.SIMULATED) {
            sample.simulatedAccelerationMps2?.takeIf { it.isFinite() }
        } else {
            deriveRealAcceleration(
                smoothedSpeedMps = smoothedSpeedMps,
                prevSpeedMps = prevValidSpeedMps,
                dtMs = dtMs,
                horizAcc = cleanHorizAcc,
                prevHorizAcc = previous?.horizontalAccuracyMeters
            )
        }

        val isMoving: Boolean? = smoothedSpeedMps?.let { it >= MOVING_THRESHOLD_MPS }
        val resolvedBearing = VehicleGeoMath.normalizeBearing(sample.bearingDegrees)
            ?: if (previous != null && !sourceSwitched && (isMoving == true)) {
                val dist = VehicleGeoMath.haversineMeters(
                    previous.latitude, previous.longitude,
                    sample.latitude, sample.longitude
                )
                if (dist >= 2.0) {
                    VehicleGeoMath.bearingDegrees(
                        previous.latitude, previous.longitude,
                        sample.latitude, sample.longitude
                    )
                } else {
                    currentState.bearingDegrees
                }
            } else {
                currentState.bearingDegrees
            }

        prevSample = sample
        prevFixTimestampMs = sample.fixTimestampMs
        prevValidSpeedMps = smoothedSpeedMps
        filteredSpeedMps = smoothedSpeedMps

        val mode = when (sample.source) {
            VehicleLocationSource.SIMULATED -> VehicleTrackingMode.NAVIGATING_SIMULATED
            VehicleLocationSource.REAL_GPS ->
                if (currentState.isNavigating) VehicleTrackingMode.NAVIGATING_REAL_GPS else VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS
            VehicleLocationSource.NONE -> currentState.trackingMode
        }

        currentState = currentState.copy(
            trackingMode = mode,
            status = VehicleTelemetryStatus.ACTIVE,
            hasLocationPermission = if (sample.source == VehicleLocationSource.REAL_GPS) true else currentState.hasLocationPermission,
            isGpsAvailable = true,
            locationSource = sample.source,
            isLocationValid = true,
            isLocationFresh = true,
            isMoving = isMoving,
            latitude = sample.latitude,
            longitude = sample.longitude,
            speedMps = smoothedSpeedMps,
            speedKmh = smoothedSpeedMps?.times(3.6f),
            longitudinalAccelerationMps2 = accelMps2,
            bearingDegrees = resolvedBearing,
            horizontalAccuracyMeters = cleanHorizAcc,
            speedAccuracyMps = cleanSpeedAcc,
            bearingAccuracyDegrees = cleanBearingAcc,
            fixTimestampMs = sample.fixTimestampMs,
            monotonicSampleMs = sample.monotonicElapsedMs,
            sampleAgeMs = 0L,
            updateTimestampMs = sample.fixTimestampMs
        )
        return currentState
    }

    @Synchronized
    fun evaluateFreshness(nowMonotonicMs: Long, nowEpochMs: Long = System.currentTimeMillis()): VehicleTelemetryState {
        val lastMono = currentState.monotonicSampleMs ?: return currentState
        if (!currentState.isLocationValid || currentState.trackingMode == VehicleTrackingMode.IDLE) {
            return currentState
        }
        val age = (nowMonotonicMs - lastMono).coerceAtLeast(0L)
        val fresh = age <= staleThresholdMs
        val nextStatus = when {
            !currentState.hasLocationPermission && currentState.locationSource != VehicleLocationSource.SIMULATED ->
                VehicleTelemetryStatus.NO_PERMISSION
            !fresh ->
                VehicleTelemetryStatus.STALE
            else ->
                VehicleTelemetryStatus.ACTIVE
        }
        if (nextStatus != currentState.status || fresh != currentState.isLocationFresh || abs((currentState.sampleAgeMs ?: -1L) - age) >= 250L) {
            currentState = currentState.copy(
                status = nextStatus,
                isLocationFresh = fresh,
                sampleAgeMs = age,
                longitudinalAccelerationMps2 = if (!fresh) null else currentState.longitudinalAccelerationMps2,
                updateTimestampMs = nowEpochMs
            )
        }
        return currentState
    }

    @Synchronized
    fun reset() {
        resetKinematics()
        currentState = VehicleTelemetryState()
    }

    private fun resetKinematics() {
        prevSample = null
        prevValidSpeedMps = null
        filteredSpeedMps = null
        filteredAccelMps2 = null
        prevFixTimestampMs = null
    }

    private fun resolveRealGpsSpeed(
        sample: RawLocationSample,
        previous: RawLocationSample?,
        dtMs: Long,
        gpsSpeed: Float?,
        horizAcc: Float?
    ): Float? {
        if (gpsSpeed != null) {
            // Suppress minor GPS stationary wobble when accuracy indicates stationary jitter
            if (gpsSpeed < STATIONARY_SPEED_SNAP_MPS && previous != null && dtMs in 1L..5_000L) {
                val disp = VehicleGeoMath.haversineMeters(
                    previous.latitude, previous.longitude,
                    sample.latitude, sample.longitude
                )
                val noiseFloor = ((horizAcc ?: 6f) + (previous.horizontalAccuracyMeters ?: 6f)) * 0.35
                if (disp < noiseFloor && gpsSpeed < STATIONARY_SPEED_SNAP_MPS) {
                    return 0f
                }
            }
            return gpsSpeed
        }

        // Conservative fallback only when accuracy and interval support meaningful derivation
        if (previous == null || previous.source != VehicleLocationSource.REAL_GPS) return null
        if (dtMs !in MIN_FALLBACK_SPEED_DT_MS..MAX_DERIVE_DT_MS) return null
        val acc1 = previous.horizontalAccuracyMeters
        val acc2 = horizAcc
        if ((acc1 != null && acc1 > MAX_ACCEL_ACCURACY_M) || (acc2 != null && acc2 > MAX_ACCEL_ACCURACY_M)) {
            return null
        }

        val disp = VehicleGeoMath.haversineMeters(
            previous.latitude, previous.longitude,
            sample.latitude, sample.longitude
        )
        val combinedNoise = ((acc1 ?: 8f) + (acc2 ?: 8f)) * 0.5
        if (disp <= maxOf(2.0, combinedNoise * 0.6)) {
            return 0f
        }
        val derived = (disp / (dtMs / 1000.0)).toFloat()
        return derived.takeIf { it.isFinite() && it <= MAX_PLAUSIBLE_SPEED_MPS }
    }

    private fun deriveRealAcceleration(
        smoothedSpeedMps: Float?,
        prevSpeedMps: Float?,
        dtMs: Long,
        horizAcc: Float?,
        prevHorizAcc: Float?
    ): Float? {
        if (smoothedSpeedMps == null || prevSpeedMps == null) {
            filteredAccelMps2 = null
            return null
        }
        if (dtMs !in MIN_ACCEL_DT_MS..MAX_DERIVE_DT_MS) {
            filteredAccelMps2 = null
            return null
        }
        if ((horizAcc != null && horizAcc > MAX_ACCEL_ACCURACY_M) ||
            (prevHorizAcc != null && prevHorizAcc > MAX_ACCEL_ACCURACY_M)
        ) {
            filteredAccelMps2 = null
            return null
        }
        if (smoothedSpeedMps == 0f && prevSpeedMps == 0f) {
            filteredAccelMps2 = 0f
            return 0f
        }

        val dtSec = dtMs / 1000.0f
        val rawAccel = ((smoothedSpeedMps - prevSpeedMps) / dtSec)
            .coerceIn(-MAX_DECEL_MAGNITUDE_MPS2, MAX_ACCEL_MAGNITUDE_MPS2)

        val prevFilt = filteredAccelMps2
        val filtered = if (prevFilt == null) {
            rawAccel
        } else {
            ACCEL_EMA_ALPHA * rawAccel + (1f - ACCEL_EMA_ALPHA) * prevFilt
        }
        val quantized = if (abs(filtered) < ACCEL_DEADBAND_MPS2) 0f else filtered
        filteredAccelMps2 = quantized
        return quantized
    }

    companion object {
        const val DEFAULT_STALE_THRESHOLD_MS = 5_000L
        const val MOVING_THRESHOLD_MPS = 0.5f
        private const val STATIONARY_SPEED_SNAP_MPS = 0.35f
        private const val MIN_ACCEL_DT_MS = 200L
        private const val MIN_FALLBACK_SPEED_DT_MS = 500L
        private const val MAX_DERIVE_DT_MS = 5_000L
        private const val MAX_ACCEL_ACCURACY_M = 35f
        private const val MAX_PLAUSIBLE_ACCURACY_M = 500f
        private const val MAX_PLAUSIBLE_SPEED_MPS = 95f // ~342 km/h sanity cap
        private const val MAX_ACCEL_MAGNITUDE_MPS2 = 6.0f
        private const val MAX_DECEL_MAGNITUDE_MPS2 = 9.0f
        private const val SPEED_EMA_ALPHA = 0.65f
        private const val ACCEL_EMA_ALPHA = 0.45f
        private const val ACCEL_DEADBAND_MPS2 = 0.08f
    }
}
