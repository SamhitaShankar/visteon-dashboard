package org.maplibre.navigation.android.navigation.ui.v5.instruction.turnlane

import org.maplibre.navigation.core.models.BannerComponents
import org.maplibre.navigation.core.models.BannerText
import org.maplibre.navigation.core.models.IntersectionLanes
import org.maplibre.navigation.core.navigation.NavigationConstants
import org.maplibre.navigation.core.routeprogress.RouteProgress
import kotlin.math.max

/**
 * Resolves turn-lane guidance cleanly from either BannerInstructions.sub lane components
 * or upcoming StepIntersection.lanes (as produced by Valhalla / OSRM routing responses).
 * Never fabricates lanes when routing data does not include them.
 */
object TurnLaneResolver {

    const val LANE_APPROACH_WINDOW_METERS = 800.0
    private const val PASSED_TOLERANCE_METERS = -15.0

    @JvmStatic
    fun normalizeIndication(raw: String?): String? {
        val norm = raw?.trim()?.lowercase()?.replace('_', ' ') ?: return null
        if (norm.isEmpty()) return null
        return when (norm) {
            "through" -> NavigationConstants.TURN_LANE_INDICATION_STRAIGHT
            "none" -> null
            else -> norm
        }
    }

    @JvmStatic
    fun normalizeDirections(rawIndications: List<String>): List<String> {
        if (rawIndications.isEmpty()) return emptyList()
        val mapped = rawIndications.mapNotNull { normalizeIndication(it) }.distinct()
        if (mapped.isNotEmpty()) return mapped
        val hasUnmarkedLane = rawIndications.any { it.trim().equals("none", ignoreCase = true) }
        return if (hasUnmarkedLane) listOf(NavigationConstants.TURN_LANE_INDICATION_STRAIGHT) else emptyList()
    }

    @JvmStatic
    fun isLaneRecommended(lane: IntersectionLanes): Boolean {
        return lane.active ?: lane.valid ?: false
    }

    @JvmStatic
    fun findRelevantIntersectionLanes(routeProgress: RouteProgress?): List<IntersectionLanes> {
        val legProgress = routeProgress?.currentLegProgress ?: return emptyList()
        val currentStep = legProgress.currentStep
        val stepDistanceRemaining = legProgress.currentStepProgress.distanceRemaining
        val stepDistanceTraveled = max(0.0, currentStep.distance - stepDistanceRemaining)

        val upcomingInter = legProgress.upcomingIntersection
        if (upcomingInter != null && !upcomingInter.lanes.isNullOrEmpty()) {
            val distAlong = legProgress.intersectionDistancesAlongStep?.get(upcomingInter)
            if (distAlong == null) {
                return upcomingInter.lanes.orEmpty()
            }
            val distToIntersection = distAlong - stepDistanceTraveled
            if (distToIntersection in PASSED_TOLERANCE_METERS..LANE_APPROACH_WINDOW_METERS) {
                return upcomingInter.lanes.orEmpty()
            }
            return emptyList()
        }

        if (upcomingInter == null && stepDistanceRemaining <= LANE_APPROACH_WINDOW_METERS) {
            val nextManeuverInter = legProgress.upComingStep?.intersections?.firstOrNull()
            if (nextManeuverInter != null && !nextManeuverInter.lanes.isNullOrEmpty()) {
                return nextManeuverInter.lanes.orEmpty()
            }
        }

        return emptyList()
    }

    @JvmStatic
    fun resolveTurnLanes(
        routeProgress: RouteProgress?,
        subText: BannerText?
    ): List<BannerComponents> {
        val bannerLanes = subText?.components
            ?.filter { it.type == BannerComponents.Type.LANE && !it.directions.isNullOrEmpty() }
            ?.mapNotNull { comp ->
                val dirs = normalizeDirections(comp.directions.orEmpty())
                if (dirs.isEmpty()) return@mapNotNull null
                val modifierHint = normalizeIndication(comp.text) ?: ""
                comp.toBuilder()
                    .withDirections(dirs)
                    .withActive(comp.active ?: false)
                    .build()
                    .let { built ->
                        if (built.text == modifierHint) built
                        else BannerComponents.Builder(modifierHint, BannerComponents.Type.LANE)
                            .withDirections(dirs)
                            .withActive(built.active)
                            .build()
                    }
            }
        if (!bannerLanes.isNullOrEmpty()) {
            return bannerLanes
        }

        val intersectionLanes = findRelevantIntersectionLanes(routeProgress)
        if (intersectionLanes.isEmpty()) {
            return emptyList()
        }

        return intersectionLanes.mapNotNull { lane ->
            val dirs = normalizeDirections(lane.indications.orEmpty())
            if (dirs.isEmpty()) return@mapNotNull null
            val recommended = isLaneRecommended(lane)
            val validHint = normalizeIndication(lane.validIndication) ?: ""
            BannerComponents.Builder(validHint, BannerComponents.Type.LANE)
                .withDirections(dirs)
                .withActive(recommended)
                .build()
        }
    }

    @JvmStatic
    fun resolveEffectiveModifier(bannerModifier: String?, routeProgress: RouteProgress?): String {
        if (!bannerModifier.isNullOrBlank()) {
            return bannerModifier
        }
        val upcomingModifier = routeProgress?.currentLegProgress?.upComingStep?.maneuver?.modifier?.text
        if (!upcomingModifier.isNullOrBlank()) {
            return upcomingModifier
        }
        return routeProgress?.currentLegProgress?.currentStep?.maneuver?.modifier?.text ?: ""
    }
}
