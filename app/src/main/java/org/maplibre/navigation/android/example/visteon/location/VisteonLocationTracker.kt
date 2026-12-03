package org.maplibre.navigation.android.example.visteon.location

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.maplibre.navigation.core.location.Location
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Centralized coordinator for continuous vehicle telemetry ([VehicleTelemetryState]).
 *
 * Ownership rules:
 * - During active navigation (Real GPS or Simulated): consumes fixes pushed from [VisteonNavigationBridge]
 *   and [VariableSpeedRouteSimulator], registering zero redundant GPS subscriptions.
 * - Outside navigation: subscribes to a single platform [LocationManager] feed ONLY when
 *   dashboard tracking is explicitly enabled and authorized by an active dashboard session
 *   with runtime location permission granted.
 * - On stop, disconnect, permission revocation, or idle transition: tears down platform GPS
 *   subscriptions cleanly so no unnecessary background location work occurs.
 */
object VisteonLocationTracker {

    private val processor = VehicleDynamicsProcessor()
    private val _telemetryState = MutableStateFlow(VehicleTelemetryState())
    val telemetryState: StateFlow<VehicleTelemetryState> = _telemetryState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }
    private val initialized = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private var locationManager: LocationManager? = null
    private var dashboardTrackingEnabled: Boolean = true
    private var dashboardSessionAuthorized: Boolean = false
    private var activeNavRunning: Boolean = false
    private var activeNavSimulated: Boolean = false

    private var latestSessionId: String? = null
    private var latestRouteId: String? = null
    private var latestRouteRev: Int = 0
    private var latestTotalDistM: Double? = null
    private var latestTraveledDistM: Double? = null
    private var latestRemainingDistM: Double? = null
    private var latestProgressFrac: Float? = null
    private var latestSpeedLimitKmh: Float? = null
    private var latestSpeedLimitSource: SpeedLimitSource = SpeedLimitSource.UNKNOWN
    private var latestSpeedLimitValid: Boolean = false
    private var simulatedGpsLossActive: Boolean = false

    private var gpsSubscribed: Boolean = false
    private var staleWatchdogJob: Job? = null

    private val platformListener = object : LocationListener {
        override fun onLocationChanged(location: android.location.Location) {
            if (activeNavRunning) return
            val sample = fromAndroidLocation(location, VehicleLocationSource.REAL_GPS)
            ingestRawSample(sample)
        }

        @Deprecated("Deprecated in LocationListener")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {
            refreshEnvironmentAndSubscription()
        }
        override fun onProviderDisabled(provider: String) {
            refreshEnvironmentAndSubscription()
        }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (locationManager == null) {
            locationManager = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        }
        if (initialized.compareAndSet(false, true)) {
            refreshEnvironmentAndSubscription()
        }
    }

    fun setDashboardTrackingAuthorization(authorized: Boolean, enabledByUser: Boolean = dashboardTrackingEnabled) {
        synchronized(this) {
            dashboardSessionAuthorized = authorized
            dashboardTrackingEnabled = enabledByUser
            refreshEnvironmentAndSubscriptionLocked()
        }
    }

    fun updateNavigationContext(
        isNavigating: Boolean,
        isSimulated: Boolean,
        sessionId: String?,
        routeId: String?,
        routeRevision: Int,
        routeTotalDistanceMeters: Double?,
        routeDistanceTraveledMeters: Double?,
        routeDistanceRemainingMeters: Double?,
        routeProgressFraction: Float?,
        speedLimitKmh: Float? = latestSpeedLimitKmh,
        speedLimitSource: SpeedLimitSource = latestSpeedLimitSource,
        isSpeedLimitValid: Boolean = latestSpeedLimitValid
    ) {
        synchronized(this) {
            activeNavRunning = isNavigating
            activeNavSimulated = isNavigating && isSimulated
            if (!activeNavSimulated) {
                simulatedGpsLossActive = false
            }
            latestSessionId = sessionId
            latestRouteId = routeId
            latestRouteRev = routeRevision
            latestTotalDistM = routeTotalDistanceMeters
            latestTraveledDistM = routeDistanceTraveledMeters
            latestRemainingDistM = routeDistanceRemainingMeters
            latestProgressFrac = routeProgressFraction
            latestSpeedLimitKmh = if (isNavigating) speedLimitKmh else null
            latestSpeedLimitSource = if (isNavigating) speedLimitSource else SpeedLimitSource.UNKNOWN
            latestSpeedLimitValid = if (isNavigating) isSpeedLimitValid else false
            refreshEnvironmentAndSubscriptionLocked()
        }
    }

    fun setSimulatedGpsLost(lost: Boolean) {
        synchronized(this) {
            if (!activeNavSimulated && lost) return
            simulatedGpsLossActive = lost
            refreshEnvironmentAndSubscriptionLocked()
        }
    }

    fun onNavigationLocationTick(
        location: Location,
        isSimulated: Boolean,
        simulatedAccelerationMps2: Float? = null
    ) {
        val sample = RawLocationSample(
            latitude = location.latitude,
            longitude = location.longitude,
            altitudeMeters = location.altitude,
            bearingDegrees = location.bearing,
            gpsSpeedMps = location.speedMetersPerSeconds,
            horizontalAccuracyMeters = location.accuracyMeters,
            speedAccuracyMps = if (isSimulated) 0.2f else null,
            bearingAccuracyDegrees = if (isSimulated) 2.0f else null,
            fixTimestampMs = location.timeMilliseconds ?: System.currentTimeMillis(),
            monotonicElapsedMs = safeElapsedRealtimeMs(),
            source = if (isSimulated) VehicleLocationSource.SIMULATED else VehicleLocationSource.REAL_GPS,
            simulatedAccelerationMps2 = simulatedAccelerationMps2
        )
        ingestRawSample(sample)
    }

    fun onSimulatorSample(sample: RawLocationSample) {
        if (simulatedGpsLossActive) return
        ingestRawSample(sample)
    }

    fun refreshEnvironmentAndSubscription() {
        synchronized(this) {
            refreshEnvironmentAndSubscriptionLocked()
        }
    }

    fun hasActiveSubscription(): Boolean = gpsSubscribed

    fun isStandaloneTrackingActive(): Boolean {
        return !activeNavRunning && dashboardSessionAuthorized && dashboardTrackingEnabled && hasLocationPermission()
    }

    private fun ingestRawSample(sample: RawLocationSample) {
        synchronized(this) {
            val updated = processor.onLocationSample(sample)
            _telemetryState.value = updated
            ensureWatchdogRunningLocked()
        }
    }

    private fun refreshEnvironmentAndSubscriptionLocked() {
        val hasPerm = hasLocationPermission()
        val gpsAvailable = hasAnyLocationProviderEnabled() && !simulatedGpsLossActive
        val mode = when {
            activeNavRunning && activeNavSimulated -> VehicleTrackingMode.NAVIGATING_SIMULATED
            activeNavRunning -> VehicleTrackingMode.NAVIGATING_REAL_GPS
            dashboardSessionAuthorized && dashboardTrackingEnabled -> VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS
            else -> VehicleTrackingMode.IDLE
        }

        val updated = processor.updateContext(
            trackingMode = mode,
            hasLocationPermission = hasPerm,
            isGpsAvailable = gpsAvailable,
            isNavigating = activeNavRunning,
            sessionId = latestSessionId,
            routeId = latestRouteId,
            routeRevision = latestRouteRev,
            routeTotalDistanceMeters = latestTotalDistM,
            routeDistanceTraveledMeters = latestTraveledDistM,
            routeDistanceRemainingMeters = latestRemainingDistM,
            routeProgressFraction = latestProgressFrac,
            speedLimitKmh = latestSpeedLimitKmh,
            speedLimitSource = latestSpeedLimitSource,
            isSpeedLimitValid = latestSpeedLimitValid,
            forceGpsUnavailable = simulatedGpsLossActive
        )
        _telemetryState.value = updated

        val shouldSubscribeStandalone = (mode == VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS) && hasPerm && gpsAvailable
        if (shouldSubscribeStandalone && !gpsSubscribed) {
            subscribePlatformGpsLocked()
        } else if (!shouldSubscribeStandalone && gpsSubscribed) {
            unsubscribePlatformGpsLocked()
        }

        if (mode == VehicleTrackingMode.IDLE) {
            stopWatchdogLocked()
        } else {
            ensureWatchdogRunningLocked()
        }
    }

    @SuppressLint("MissingPermission")
    private fun subscribePlatformGpsLocked() {
        val lm = locationManager ?: return
        val provider = selectBestProvider(lm) ?: return
        gpsSubscribed = true
        mainHandler?.post {
            try {
                if (!gpsSubscribed) return@post
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val req = LocationRequest.Builder(250L)
                        .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateDistanceMeters(0f)
                        .build()
                    lm.requestLocationUpdates(provider, req, { runnable -> mainHandler?.post(runnable) }, platformListener)
                } else {
                    @Suppress("DEPRECATION")
                    lm.requestLocationUpdates(provider, 250L, 0f, platformListener, Looper.getMainLooper())
                }
                lm.getLastKnownLocation(provider)?.let { lastLoc ->
                    if (!activeNavRunning) {
                        val ageMs = System.currentTimeMillis() - lastLoc.time
                        if (ageMs in 0L..10_000L) {
                            ingestRawSample(fromAndroidLocation(lastLoc, VehicleLocationSource.REAL_GPS))
                        }
                    }
                }
            } catch (se: SecurityException) {
                gpsSubscribed = false
                Timber.w(se, "Location permission missing while subscribing standalone tracker")
            } catch (e: Exception) {
                gpsSubscribed = false
                Timber.w(e, "Failed to subscribe platform location updates")
            }
        }
    }

    private fun unsubscribePlatformGpsLocked() {
        gpsSubscribed = false
        val lm = locationManager ?: return
        mainHandler?.post {
            runCatching { lm.removeUpdates(platformListener) }
        }
    }

    private fun ensureWatchdogRunningLocked() {
        if (staleWatchdogJob?.isActive == true) return
        staleWatchdogJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                synchronized(this@VisteonLocationTracker) {
                    if (_telemetryState.value.trackingMode == VehicleTrackingMode.IDLE) {
                        return@launch
                    }
                    val nowMono = safeElapsedRealtimeMs()
                    val nowEpoch = System.currentTimeMillis()
                    _telemetryState.value = processor.evaluateFreshness(nowMono, nowEpoch)
                }
            }
        }
    }

    private fun stopWatchdogLocked() {
        staleWatchdogJob?.cancel()
        staleWatchdogJob = null
    }

    private fun hasLocationPermission(): Boolean {
        val ctx = appContext ?: return false
        val fine = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun hasAnyLocationProviderEnabled(): Boolean {
        val lm = locationManager ?: return false
        return runCatching {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER))
        }.getOrDefault(false)
    }

    private fun selectBestProvider(lm: LocationManager): String? {
        val providers = runCatching { lm.allProviders }.getOrDefault(emptyList())
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && providers.contains(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            providers.contains(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            providers.contains(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> null
        }
    }

    private fun fromAndroidLocation(
        loc: android.location.Location,
        source: VehicleLocationSource
    ): RawLocationSample {
        val monoMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && loc.elapsedRealtimeNanos > 0L) {
            loc.elapsedRealtimeNanos / 1_000_000L
        } else {
            safeElapsedRealtimeMs()
        }
        val speedAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasSpeedAccuracy()) {
            loc.speedAccuracyMetersPerSecond
        } else null
        val bearingAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasBearingAccuracy()) {
            loc.bearingAccuracyDegrees
        } else null

        return RawLocationSample(
            latitude = loc.latitude,
            longitude = loc.longitude,
            altitudeMeters = if (loc.hasAltitude()) loc.altitude else null,
            bearingDegrees = if (loc.hasBearing()) loc.bearing else null,
            gpsSpeedMps = if (loc.hasSpeed()) loc.speed else null,
            horizontalAccuracyMeters = if (loc.hasAccuracy()) loc.accuracy else null,
            speedAccuracyMps = speedAcc,
            bearingAccuracyDegrees = bearingAcc,
            fixTimestampMs = loc.time.takeIf { it > 0L } ?: System.currentTimeMillis(),
            monotonicElapsedMs = monoMs,
            source = source
        )
    }

    private fun safeElapsedRealtimeMs(): Long {
        return runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
    }
}
