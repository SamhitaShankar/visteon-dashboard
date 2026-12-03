package org.maplibre.navigation.android.example.visteon.fuel

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.sensors.VisteonAnalogSensorManager
import timber.log.Timber
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

enum class PetrolPumpDiscoveryStatus(val label: String) {
    INACTIVE("Inactive (Fuel above threshold or no BLE reading)"),
    PERMISSION_REQUIRED("Location permission required"),
    GPS_DISABLED("GPS / Location services are turned off"),
    NO_FIX("Waiting for GPS location fix"),
    SEARCHING("Searching nearby petrol pumps…"),
    FOUND("Nearby petrol pumps ready"),
    NOT_FOUND("No petrol pumps found within 15 km"),
    ERROR("Lookup error")
}

data class PetrolPumpUiState(
    val isAutoRecommendationActive: Boolean = false,
    val triggeredEpisodeId: Long = 0L,
    val status: PetrolPumpDiscoveryStatus = PetrolPumpDiscoveryStatus.INACTIVE,
    val statusDetail: String? = null,
    val hasLocationPermission: Boolean = false,
    val isGpsEnabled: Boolean = false,
    val stations: List<PetrolPumpStation> = emptyList(),
    val lastUpdatedMs: Long = System.currentTimeMillis()
)

/**
 * Monitors calibrated fuel percentage received over BLE from [VisteonAnalogSensorManager].
 * - Stays INACTIVE automatically while fuel is above the configured threshold (or before BLE readings arrive).
 * - Automatically activates once per low-fuel episode (avoiding repeated low-fuel alert triggers).
 * - Uses Android phone GPS to discover nearby petrol stations and launches Google Maps navigation.
 */
object VisteonPetrolPumpManager {

    private val _state = MutableStateFlow(PetrolPumpUiState())
    val state: StateFlow<PetrolPumpUiState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val initialized = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    private val service = NearbyPetrolPumpService()
    private var sensorObserveJob: Job? = null
    private var lookupJob: Job? = null

    @Volatile
    private var handledEpisodeId: Long = 0L

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        refreshLocationReadiness()

        if (initialized.compareAndSet(false, true)) {
            observeFuelChannel()
        }
    }

    fun refreshLocationReadiness() {
        val ctx = appContext ?: return
        val hasPerm = hasLocationPermission(ctx)
        val gpsOn = isLocationEnabled(ctx)
        _state.value = _state.value.copy(
            hasLocationPermission = hasPerm,
            isGpsEnabled = gpsOn,
            lastUpdatedMs = System.currentTimeMillis()
        )
    }

    /**
     * Manual retry/refresh button when low-fuel recommendation is active or user requests a fresh search.
     */
    fun triggerLookupNow(isAutomatic: Boolean = false) {
        val ctx = appContext ?: return
        val hasPerm = hasLocationPermission(ctx)
        val gpsOn = isLocationEnabled(ctx)

        if (!hasPerm) {
            _state.value = _state.value.copy(
                isAutoRecommendationActive = isAutomatic || _state.value.isAutoRecommendationActive,
                hasLocationPermission = false,
                isGpsEnabled = gpsOn,
                status = PetrolPumpDiscoveryStatus.PERMISSION_REQUIRED,
                statusDetail = "Grant Location permission to find nearby petrol pumps",
                lastUpdatedMs = System.currentTimeMillis()
            )
            return
        }

        if (!gpsOn) {
            _state.value = _state.value.copy(
                isAutoRecommendationActive = isAutomatic || _state.value.isAutoRecommendationActive,
                hasLocationPermission = true,
                isGpsEnabled = false,
                status = PetrolPumpDiscoveryStatus.GPS_DISABLED,
                statusDetail = "Enable GPS / Location on your phone to search nearby petrol pumps",
                lastUpdatedMs = System.currentTimeMillis()
            )
            return
        }

        val coords = resolvePhoneGpsCoordinates(ctx)
        if (coords == null) {
            _state.value = _state.value.copy(
                isAutoRecommendationActive = isAutomatic || _state.value.isAutoRecommendationActive,
                hasLocationPermission = true,
                isGpsEnabled = true,
                status = PetrolPumpDiscoveryStatus.NO_FIX,
                statusDetail = "Phone GPS fix unavailable yet — open Navigation map or move outdoors",
                lastUpdatedMs = System.currentTimeMillis()
            )
            return
        }

        val (lat, lon) = coords
        lookupJob?.cancel()
        _state.value = _state.value.copy(
            isAutoRecommendationActive = isAutomatic || _state.value.isAutoRecommendationActive,
            hasLocationPermission = true,
            isGpsEnabled = true,
            status = PetrolPumpDiscoveryStatus.SEARCHING,
            statusDetail = "Searching petrol pumps near (${String.format("%.4f", lat)}, ${String.format("%.4f", lon)})…",
            lastUpdatedMs = System.currentTimeMillis()
        )

        lookupJob = scope.launch {
            val result = service.findNearbyPetrolPumps(lat, lon, maxResults = 5)
            val now = System.currentTimeMillis()
            result.onSuccess { stations ->
                if (stations.isNotEmpty()) {
                    _state.value = _state.value.copy(
                        status = PetrolPumpDiscoveryStatus.FOUND,
                        statusDetail = "Found ${stations.size} nearby petrol station(s)",
                        stations = stations,
                        lastUpdatedMs = now
                    )
                } else {
                    _state.value = _state.value.copy(
                        status = PetrolPumpDiscoveryStatus.NOT_FOUND,
                        statusDetail = "No petrol pumps found within 15 km",
                        stations = emptyList(),
                        lastUpdatedMs = now
                    )
                }
            }.onFailure { err ->
                Timber.w(err, "Nearby petrol pump lookup failed")
                _state.value = _state.value.copy(
                    status = PetrolPumpDiscoveryStatus.ERROR,
                    statusDetail = "Lookup failed: ${err.message ?: "network error"}",
                    lastUpdatedMs = now
                )
            }
        }
    }

    /**
     * Opens Google Maps turn-by-turn navigation to the chosen petrol pump (with safe fallback).
     */
    fun launchGoogleMapsNavigation(context: Context, station: PetrolPumpStation): Boolean {
        val navUri = Uri.parse("google.navigation:q=${station.latitude},${station.longitude}")
        val mapsIntent = Intent(Intent.ACTION_VIEW, navUri).apply {
            setPackage("com.google.android.apps.maps")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            if (mapsIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(mapsIntent)
                true
            } else {
                val encodedLabel = URLEncoder.encode(station.name, "UTF-8")
                val geoIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("geo:${station.latitude},${station.longitude}?q=${station.latitude},${station.longitude}($encodedLabel)")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                if (geoIntent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(geoIntent)
                    true
                } else {
                    val webIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.google.com/maps/dir/?api=1&destination=${station.latitude},${station.longitude}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(webIntent)
                    true
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed launching Google Maps navigation to %s", station.name)
            false
        }
    }

    private fun observeFuelChannel() {
        sensorObserveJob?.cancel()
        sensorObserveJob = scope.launch {
            VisteonAnalogSensorManager.state.collect { sensorState ->
                val fuel = sensorState.fuel
                if (!fuel.hasReading || !fuel.isLowFuel) {
                    // Keep automatic recommendation inactive when fuel is above threshold or no BLE reading exists
                    if (_state.value.isAutoRecommendationActive) {
                        lookupJob?.cancel()
                        service.cancelActiveLookup()
                        _state.value = _state.value.copy(
                            isAutoRecommendationActive = false,
                            status = PetrolPumpDiscoveryStatus.INACTIVE,
                            statusDetail = if (fuel.hasReading) {
                                "Fuel (${fuel.fuelPercent}%) is above ${fuel.lowFuelThresholdPercent}% threshold"
                            } else {
                                "Awaiting calibrated fuel reading over BLE"
                            },
                            stations = emptyList(),
                            lastUpdatedMs = System.currentTimeMillis()
                        )
                    }
                    return@collect
                }

                // Fuel dropped below configured threshold: trigger ONLY once per episode ID
                val episode = fuel.lowFuelAlertEpisodeId
                if (episode > 0L && episode != handledEpisodeId) {
                    handledEpisodeId = episode
                    _state.value = _state.value.copy(
                        isAutoRecommendationActive = true,
                        triggeredEpisodeId = episode
                    )
                    triggerLookupNow(isAutomatic = true)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolvePhoneGpsCoordinates(context: Context): Pair<Double, Double>? {
        val nav = VisteonNavigationBridge.navigationState.value
        if (nav.currentLatitude != null && nav.currentLongitude != null) {
            return nav.currentLatitude to nav.currentLongitude
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        var best: Location? = null
        for (provider in providers) {
            val loc = try {
                lm.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: Exception) {
                null
            }
            if (loc != null && (best == null || loc.time > best.time)) {
                best = loc
            }
        }
        return best?.let { it.latitude to it.longitude }
    }

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }
}
