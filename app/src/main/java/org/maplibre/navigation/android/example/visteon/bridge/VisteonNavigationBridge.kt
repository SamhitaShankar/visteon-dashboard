package org.maplibre.navigation.android.example.visteon.bridge

import android.content.Context
import android.text.format.DateFormat
import android.view.ViewGroup
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.android.example.visteon.ui.VisteonDiagnosticsOverlay
import org.maplibre.navigation.android.navigation.ui.v5.listeners.NavigationCustomViewBinder
import org.maplibre.navigation.android.navigation.ui.v5.listeners.NavigationListener
import org.maplibre.navigation.android.navigation.ui.v5.utils.DistanceFormatter
import org.maplibre.navigation.android.navigation.ui.v5.utils.time.TimeFormatter
import org.maplibre.navigation.core.location.Location
import org.maplibre.navigation.core.milestone.BannerInstructionMilestone
import org.maplibre.navigation.core.milestone.Milestone
import org.maplibre.navigation.core.milestone.MilestoneEventListener
import org.maplibre.navigation.core.models.BannerInstructions
import org.maplibre.navigation.core.models.UnitType
import org.maplibre.navigation.core.navigation.MapLibreNavigationOptions
import org.maplibre.navigation.core.routeprogress.ProgressChangeListener
import org.maplibre.navigation.core.routeprogress.RouteProgress
import org.maplibre.navigation.core.utils.RouteUtils
import java.util.Calendar

/**
 * Singleton navigation data bridge connecting MapLibre navigation callbacks
 * directly to a reactive StateFlow<VisteonNavigationState>.
 */
object VisteonNavigationBridge : ProgressChangeListener, MilestoneEventListener, NavigationListener, NavigationCustomViewBinder {

    private val _navigationState = MutableStateFlow(VisteonNavigationState.IDLE)
    val navigationState: StateFlow<VisteonNavigationState> = _navigationState.asStateFlow()

    private val routeUtils = RouteUtils()
    private var distanceFormatter: DistanceFormatter? = null
    private var isSimulating: Boolean = false
    private var lastBannerInstructions: BannerInstructions? = null
    private var appContext: Context? = null

    // Destination Telemetry
    private var currentDestinationName: String? = null
    private var currentDestinationLat: Double? = null
    private var currentDestinationLon: Double? = null

    /**
     * Prepares the bridge before navigation starts.
     */
    fun prepareSession(
        context: Context,
        isSimulated: Boolean,
        destinationName: String? = null,
        destinationLat: Double? = null,
        destinationLon: Double? = null
    ) {
        this.appContext = context.applicationContext
        this.isSimulating = isSimulated
        this.currentDestinationName = destinationName
        this.currentDestinationLat = destinationLat
        this.currentDestinationLon = destinationLon
        this.distanceFormatter = DistanceFormatter(
            context.applicationContext,
            null,
            UnitType.METRIC,
            MapLibreNavigationOptions.RoundingIncrement.ROUNDING_INCREMENT_FIFTY
        )
        this.lastBannerInstructions = null
        _navigationState.value = VisteonNavigationState(
            isNavigating = true,
            isSimulated = isSimulated,
            destinationName = destinationName,
            destinationLatitude = destinationLat,
            destinationLongitude = destinationLon,
            timestampMs = System.currentTimeMillis()
        )
    }

    /**
     * Resets the bridge state to IDLE.
     */
    fun resetSession() {
        lastBannerInstructions = null
        currentDestinationName = null
        currentDestinationLat = null
        currentDestinationLon = null
        _navigationState.value = VisteonNavigationState.IDLE
    }

    override fun onNavigationRunning() {
        _navigationState.value = _navigationState.value.copy(
            isNavigating = true,
            timestampMs = System.currentTimeMillis()
        )
    }

    override fun onCancelNavigation() {
        resetSession()
    }

    override fun onNavigationFinished() {
        resetSession()
    }

    override fun onBindCustomView(container: ViewGroup, lifecycleOwner: LifecycleOwner) {
        VisteonDiagnosticsOverlay(container, lifecycleOwner)
    }

    override fun onMilestoneEvent(
        routeProgress: RouteProgress,
        instruction: String?,
        milestone: Milestone
    ) {
        if (milestone is BannerInstructionMilestone) {
            val instructions = milestone.bannerInstructions
            if (instructions != null) {
                lastBannerInstructions = instructions
            }
        }
        if (routeUtils.isArrivalEvent(routeProgress, milestone)) {
            val currentState = _navigationState.value
            _navigationState.value = currentState.copy(
                instructionText = "You have arrived",
                stepDistanceRemainingMeters = 0.0,
                formattedStepDistance = "0 m",
                routeDistanceRemainingMeters = 0.0,
                formattedRouteDistance = "0 m",
                routeDurationRemainingSeconds = 0.0,
                formattedRouteDuration = "0 min",
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    override fun onProgressChange(location: Location, routeProgress: RouteProgress) {
        val legProgress = routeProgress.currentLegProgress
        val currentStep = legProgress.currentStep
        val stepDistanceRemaining = legProgress.stepDistanceRemaining

        val activeBanner = routeUtils.findCurrentBannerInstructions(currentStep, stepDistanceRemaining)
            ?: lastBannerInstructions
            ?: currentStep.bannerInstructions?.firstOrNull()

        val primaryBanner = activeBanner?.primary
        val maneuver = currentStep.maneuver

        val maneuverType = primaryBanner?.type ?: maneuver.type
        val maneuverModifier = primaryBanner?.modifier ?: maneuver.modifier
        val maneuverTypeRaw = primaryBanner?.type?.text ?: maneuver.type?.text
        val maneuverModifierRaw = primaryBanner?.modifier?.text ?: maneuver.modifier?.text

        val instructionText = primaryBanner?.text
            ?: maneuver.instruction
            ?: currentStep.name
            ?: ""
        val upcomingStreetName = currentStep.name ?: primaryBanner?.text ?: ""

        val stepDistMeters = stepDistanceRemaining
        val routeDistMeters = routeProgress.distanceRemaining
        val routeDurationSec = routeProgress.durationRemaining

        val formattedStepDist = distanceFormatter?.formatDistance(stepDistMeters)?.toString()
        val formattedRouteDist = distanceFormatter?.formatDistance(routeDistMeters)?.toString()

        val currentEpoch = System.currentTimeMillis()
        val arrivalEpoch = currentEpoch + (routeDurationSec * 1000).toLong()

        val calendar = Calendar.getInstance().apply { timeInMillis = currentEpoch }
        val is24Hour = appContext?.let { DateFormat.is24HourFormat(it) } ?: false
        val formattedEta = TimeFormatter.formatTime(
            calendar,
            routeDurationSec,
            MapLibreNavigationOptions.TimeFormat.NONE_SPECIFIED,
            is24Hour
        )
        val formattedDuration = formatDuration(routeDurationSec)

        val speedKmh = location.speedMetersPerSeconds?.let { it * 3.6f }

        _navigationState.value = VisteonNavigationState(
            isNavigating = true,
            isSimulated = isSimulating,
            maneuverType = maneuverType,
            maneuverModifier = maneuverModifier,
            maneuverTypeRaw = maneuverTypeRaw,
            maneuverModifierRaw = maneuverModifierRaw,
            instructionText = instructionText,
            upcomingStreetName = upcomingStreetName,
            stepDistanceRemainingMeters = stepDistMeters,
            formattedStepDistance = formattedStepDist,
            routeDistanceRemainingMeters = routeDistMeters,
            formattedRouteDistance = formattedRouteDist,
            routeDurationRemainingSeconds = routeDurationSec,
            formattedRouteDuration = formattedDuration,
            estimatedArrivalTimestampMs = arrivalEpoch,
            formattedEstimatedArrivalTime = formattedEta,
            currentLatitude = location.latitude,
            currentLongitude = location.longitude,
            currentBearing = location.bearing,
            currentSpeedKmh = speedKmh,
            destinationName = currentDestinationName,
            destinationLatitude = currentDestinationLat,
            destinationLongitude = currentDestinationLon,
            timestampMs = currentEpoch
        )
    }

    private fun formatDuration(seconds: Double): String {
        val totalMinutes = Math.round(seconds / 60.0)
        return if (totalMinutes < 60) {
            "$totalMinutes min"
        } else {
            val hours = totalMinutes / 60
            val minutes = totalMinutes % 60
            "${hours}h ${minutes}m"
        }
    }
}

