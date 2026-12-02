package org.maplibre.navigation.android.example.visteon.bridge

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.navigation.ui.v5.instruction.turnlane.TurnLaneResolver
import org.maplibre.navigation.android.navigation.ui.v5.instruction.turnlane.TurnLaneViewData
import org.maplibre.navigation.core.location.Location
import org.maplibre.navigation.core.models.BannerComponents
import org.maplibre.navigation.core.models.BannerText
import org.maplibre.navigation.core.models.DirectionsResponse
import org.maplibre.navigation.core.routeprogress.RouteProgress
import org.maplibre.spatialk.geojson.Position

class VisteonLaneGuidanceTest {

    @Before
    fun setUp() {
        VisteonNavigationBridge.resetSession()
    }

    @After
    fun tearDown() {
        VisteonNavigationBridge.resetSession()
    }

    private fun buildValhallaOsrmFixtureWithLanes(): String = """
        {
          "code": "Ok",
          "waypoints": [
            { "location": [80.2707, 13.0827], "name": "Anna Salai" },
            { "location": [80.2800, 13.0900], "name": "Cathedral Rd" }
          ],
          "routes": [
            {
              "weight_name": "auto",
              "geometry": "qe{eiA~c||qC?|Q?jE",
              "weight": 120.0,
              "distance": 1200.0,
              "duration": 90.0,
              "legs": [
                {
                  "weight": 120.0,
                  "distance": 1200.0,
                  "summary": "Anna Salai to Cathedral Rd",
                  "duration": 90.0,
                  "steps": [
                    {
                      "intersections": [
                        {
                          "out": 0,
                          "entry": [true],
                          "location": [80.2707, 13.0827],
                          "bearings": [0]
                        },
                        {
                          "in": 2,
                          "out": 0,
                          "entry": [true, false, true],
                          "location": [80.2740, 13.0850],
                          "bearings": [0, 90, 180],
                          "lanes": [
                            { "indications": ["through"], "valid": false },
                            { "indications": ["through", "right"], "valid": true, "valid_indication": "right" },
                            { "indications": ["right"], "valid": true, "valid_indication": "right" }
                          ]
                        },
                        {
                          "in": 2,
                          "out": 0,
                          "entry": [true, true],
                          "location": [80.2760, 13.0870],
                          "bearings": [0, 180]
                        }
                      ],
                      "geometry": "qe{eiA~c||qC?|Q?jE",
                      "duration": 60.0,
                      "distance": 900.0,
                      "name": "Anna Salai",
                      "weight": 80.0,
                      "mode": "driving",
                      "driving_side": "left",
                      "maneuver": {
                        "bearing_after": 0,
                        "location": [80.2707, 13.0827],
                        "type": "depart",
                        "bearing_before": 0,
                        "instruction": "Head north on Anna Salai"
                      },
                      "bannerInstructions": [
                        {
                          "distanceAlongGeometry": 500.0,
                          "primary": {
                            "text": "Cathedral Rd",
                            "type": "turn",
                            "modifier": "right",
                            "components": [
                              { "text": "Cathedral Rd", "type": "text" }
                            ]
                          }
                        }
                      ]
                    },
                    {
                      "intersections": [
                        {
                          "in": 2,
                          "out": 1,
                          "entry": [true, true],
                          "location": [80.2780, 13.0890],
                          "bearings": [0, 90, 180],
                          "lanes": [
                            { "indications": ["left"], "valid": false, "active": false },
                            { "indications": ["right"], "valid": true, "active": true, "valid_indication": "right" }
                          ]
                        }
                      ],
                      "geometry": "qe{eiA~c||qC?|Q?jE",
                      "duration": 30.0,
                      "distance": 300.0,
                      "name": "Cathedral Rd",
                      "weight": 40.0,
                      "mode": "driving",
                      "driving_side": "left",
                      "maneuver": {
                        "bearing_after": 90,
                        "location": [80.2780, 13.0890],
                        "type": "turn",
                        "modifier": "right",
                        "bearing_before": 0,
                        "instruction": "Turn right onto Cathedral Rd"
                      }
                    }
                  ]
                }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `Valhalla OSRM lane fixture parses IntersectionLanes and drives TurnLaneResolver lifecycle`() {
        val response = DirectionsResponse.fromJson(buildValhallaOsrmFixtureWithLanes())
        val route = response.routes.first()
        val leg = route.legs.first()
        val step0 = leg.steps[0]
        val step1 = leg.steps[1]

        // 1. Verify Valhalla parser preserved IntersectionLanes (including OSRM valid without active)
        val midIntersection = step0.intersections!![1]
        assertEquals(3, midIntersection.lanes!!.size)
        assertEquals(listOf("through"), midIntersection.lanes!![0].indications)
        assertNull(midIntersection.lanes!![0].active)
        assertEquals(false, midIntersection.lanes!![0].valid)
        assertEquals(true, midIntersection.lanes!![1].valid)
        assertEquals("right", midIntersection.lanes!![1].validIndication)

        // 2. Far from lane intersection (>800m away): no premature lanes shown
        val points = listOf(Position(80.2707, 13.0827), Position(80.2780, 13.0890))
        val farProgress = RouteProgress.Builder(
            directionsRoute = route,
            legIndex = 0,
            distanceRemaining = 1200.0,
            currentStepPoints = points,
            stepIndex = 0,
            legDistanceRemaining = 1200.0,
            stepDistanceRemaining = 900.0 // traveled = 0
        )
            .withIntersections(step0.intersections)
            .withCurrentIntersection(step0.intersections!![0])
            .withUpcomingIntersection(midIntersection)
            .withIntersectionDistancesAlongStep(
                mapOf(
                    step0.intersections!![0] to 0.0,
                    midIntersection to 850.0,
                    step0.intersections!![2] to 880.0
                )
            )
            .build()

        assertTrue(TurnLaneResolver.resolveTurnLanes(farProgress, null).isEmpty())

        // 3. Approaching midIntersection (distToIntersection = 850 - 600 = 250m <= 800m): resolves 3 lanes
        val approachingMidProgress = farProgress.copy(
            stepDistanceRemaining = 300.0 // traveled = 600
        )
        val resolvedMid = TurnLaneResolver.resolveTurnLanes(approachingMidProgress, null)
        assertEquals(3, resolvedMid.size)
        assertEquals(listOf("straight"), resolvedMid[0].directions)
        assertEquals(false, resolvedMid[0].active)
        assertEquals(listOf("straight", "right"), resolvedMid[1].directions)
        assertEquals(true, resolvedMid[1].active)
        assertEquals("right", resolvedMid[1].text)
        assertEquals(listOf("right"), resolvedMid[2].directions)
        assertEquals(true, resolvedMid[2].active)

        // 4. Passed midIntersection -> upcomingIntersection is step0.intersections[2] (no lanes): clears stale lanes
        val passedMidProgress = farProgress.copy(
            stepDistanceRemaining = 20.0, // traveled = 880
            currentIntersection = midIntersection,
            upcomingIntersection = step0.intersections!![2]
        )
        assertTrue(TurnLaneResolver.resolveTurnLanes(passedMidProgress, null).isEmpty())

        // 5. Final approach to turn maneuver (upcomingIntersection == null -> uses upcomingStep.intersections[0])
        val approachingTurnProgress = farProgress.copy(
            stepDistanceRemaining = 150.0,
            currentIntersection = step0.intersections!![2],
            upcomingIntersection = null
        )
        val resolvedTurn = TurnLaneResolver.resolveTurnLanes(approachingTurnProgress, null)
        assertEquals(2, resolvedTurn.size)
        assertEquals(listOf("left"), resolvedTurn[0].directions)
        assertEquals(false, resolvedTurn[0].active)
        assertEquals(listOf("right"), resolvedTurn[1].directions)
        assertEquals(true, resolvedTurn[1].active)
        assertEquals("right", TurnLaneResolver.resolveEffectiveModifier(null, approachingTurnProgress))

        // 6. On step 1 (no upcoming lanes on final step): returns empty without fabricating lanes
        val onStep1Progress = RouteProgress.Builder(
            directionsRoute = route,
            legIndex = 0,
            distanceRemaining = 200.0,
            currentStepPoints = points,
            stepIndex = 1,
            legDistanceRemaining = 200.0,
            stepDistanceRemaining = 200.0
        )
            .withIntersections(step1.intersections)
            .withCurrentIntersection(step1.intersections!![0])
            .withUpcomingIntersection(null)
            .build()
        assertTrue(TurnLaneResolver.resolveTurnLanes(onStep1Progress, null).isEmpty())
    }

    @Test
    fun `TurnLaneViewData maps Valhalla through and combined indications cleanly with modifier or hint`() {
        val straightRight = TurnLaneViewData("straightright", "right")
        assertEquals("draw_lane_right_only", straightRight.drawMethod)

        val straightOnly = TurnLaneViewData("straightright", "straight")
        assertEquals("draw_lane_straight_only", straightOnly.drawMethod)

        val leftCombined = TurnLaneViewData("straightleft", "left")
        assertEquals("draw_lane_right_only", leftCombined.drawMethod)

        val throughOnly = TurnLaneViewData("through", "")
        assertEquals("draw_lane_straight", throughOnly.drawMethod)

        val sharpLeft = TurnLaneViewData("sharp left", "")
        assertEquals("draw_lane_right", sharpLeft.drawMethod)
    }

    @Test
    fun `VisteonNavigationBridge propagates intersection lanes to telemetry and clears stale lanes`() {
        val route = DirectionsResponse.fromJson(buildValhallaOsrmFixtureWithLanes()).routes.first()
        val step0 = route.legs.first().steps[0]
        val midIntersection = step0.intersections!![1]
        val points = listOf(Position(80.2707, 13.0827), Position(80.2780, 13.0890))
        val loc = Location(latitude = 13.0850, longitude = 80.2740)

        VisteonNavigationBridge.onNavigationRunning()

        // Progress approaching midIntersection -> bridge & BLE payload expose lanes
        val approachingMid = RouteProgress.Builder(
            directionsRoute = route,
            legIndex = 0,
            distanceRemaining = 600.0,
            currentStepPoints = points,
            stepIndex = 0,
            legDistanceRemaining = 600.0,
            stepDistanceRemaining = 300.0
        )
            .withIntersections(step0.intersections)
            .withCurrentIntersection(step0.intersections!![0])
            .withUpcomingIntersection(midIntersection)
            .withIntersectionDistancesAlongStep(
                mapOf(step0.intersections!![0] to 0.0, midIntersection to 700.0)
            )
            .build()

        VisteonNavigationBridge.onProgressChange(loc, approachingMid)
        val navWithLanes = VisteonNavigationBridge.navigationState.value
        assertNotNull(navWithLanes.laneGuidance)
        assertEquals(3, navWithLanes.laneGuidance!!.size)
        assertFalse(navWithLanes.laneGuidance!![0].active ?: false)
        assertTrue(navWithLanes.laneGuidance!![1].active ?: false)

        val telemetry = BleProtocolCodec.toNavTelemetryPayload(navWithLanes)
        assertEquals(3, telemetry.laneGuidance?.size)
        assertEquals("right", telemetry.laneGuidance?.get(1)?.validIndication)

        // Progress past intersection where no lanes exist -> bridge clears stale laneGuidance to null
        val noLanesProgress = approachingMid.copy(
            upcomingIntersection = step0.intersections!![2],
            intersectionDistancesAlongStep = mapOf(
                step0.intersections!![0] to 0.0,
                midIntersection to 700.0,
                step0.intersections!![2] to 890.0
            ),
            stepDistanceRemaining = 20.0
        )

        VisteonNavigationBridge.onProgressChange(loc, noLanesProgress)
        assertNull(VisteonNavigationBridge.navigationState.value.laneGuidance)
    }

    @Test
    fun `BannerText sub lane components take priority when present`() {
        val route = DirectionsResponse.fromJson(buildValhallaOsrmFixtureWithLanes()).routes.first()
        val points = listOf(Position(80.2707, 13.0827), Position(80.2780, 13.0890))
        val progress = RouteProgress.Builder(
            directionsRoute = route,
            legIndex = 0,
            distanceRemaining = 500.0,
            currentStepPoints = points,
            stepIndex = 0,
            legDistanceRemaining = 500.0,
            stepDistanceRemaining = 200.0
        ).build()

        val subText = BannerText(
            text = "",
            components = listOf(
                BannerComponents.Builder("", BannerComponents.Type.LANE)
                    .withDirections(listOf("through", "left"))
                    .withActive(true)
                    .build()
            )
        )

        val resolved = TurnLaneResolver.resolveTurnLanes(progress, subText)
        assertEquals(1, resolved.size)
        assertEquals(listOf("straight", "left"), resolved[0].directions)
        assertEquals(true, resolved[0].active)
    }
}
