package org.maplibre.navigation.android.example.visteon.model

import org.maplibre.navigation.core.models.ManeuverModifier
import org.maplibre.navigation.core.models.StepManeuver

data class VisteonLaneGuidance(
    val indications: List<String>,
    val valid: Boolean? = null,
    val active: Boolean? = null,
    val validIndication: String? = null
)

/**
 * Immutable snapshot of vehicle navigation state for the Visteon cluster.
 * Keeps raw numerical values separate from human-readable display formatting.
 * Null values represent genuinely unavailable data; zero is never used as a substitute.
 */
data class VisteonNavigationState(
    val isNavigating: Boolean = false,
    val isSimulated: Boolean = false,

    // Maneuver Information
    val maneuverType: StepManeuver.Type? = null,
    val maneuverModifier: ManeuverModifier.Type? = null,
    val maneuverTypeRaw: String? = null,
    val maneuverModifierRaw: String? = null,
    val instructionText: String? = null,
    val upcomingStreetName: String? = null,
    val roundaboutExitNumber: Int? = null,
    val laneGuidance: List<VisteonLaneGuidance>? = null,

    // Session & Audio State
    val isRerouting: Boolean = false,
    val hasArrived: Boolean = false,
    val isVoiceMuted: Boolean? = null,

    // Distance to next maneuver
    val stepDistanceRemainingMeters: Double? = null,
    val formattedStepDistance: String? = null,

    // Total Route Metrics
    val routeDistanceRemainingMeters: Double? = null,
    val formattedRouteDistance: String? = null,
    val routeDurationRemainingSeconds: Double? = null,
    val formattedRouteDuration: String? = null,
    val estimatedArrivalTimestampMs: Long? = null,
    val formattedEstimatedArrivalTime: String? = null,

    // Vehicle Dynamics & Coordinates
    val currentLatitude: Double? = null,
    val currentLongitude: Double? = null,
    val currentBearing: Float? = null,
    val currentSpeedKmh: Float? = null,

    // Destination Telemetry
    val destinationName: String? = null,
    val destinationLatitude: Double? = null,
    val destinationLongitude: Double? = null,

    // Metadata
    val timestampMs: Long = System.currentTimeMillis()
) {
    companion object {
        val IDLE = VisteonNavigationState(
            isNavigating = false,
            isSimulated = false,
            timestampMs = System.currentTimeMillis()
        )
    }
}
