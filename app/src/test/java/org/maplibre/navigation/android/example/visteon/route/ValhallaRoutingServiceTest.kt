package org.maplibre.navigation.android.example.visteon.route

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.spatialk.geojson.Position
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ValhallaRoutingServiceTest {

    private fun buildSampleDirectionsJson(distance: Double): String = """
        {
          "code": "Ok",
          "waypoints": [
            { "location": [80.2707, 13.0827], "name": "Start" },
            { "location": [80.2800, 13.0900], "name": "End" }
          ],
          "routes": [
            {
              "weight_name": "routability",
              "geometry": "qe{eiA~c||qC?|Q?jE",
              "weight": 100.0,
              "distance": $distance,
              "duration": 120.0,
              "legs": [
                {
                  "weight": 100.0,
                  "distance": $distance,
                  "summary": "Test Leg",
                  "duration": 120.0,
                  "steps": [
                    {
                      "intersections": [
                        { "out": 0, "entry": [true], "location": [80.2707, 13.0827], "bearings": [90] }
                      ],
                      "geometry": "qe{eiA~c||qC?|Q?jE",
                      "duration": 120.0,
                      "distance": $distance,
                      "name": "Test Street",
                      "weight": 100.0,
                      "mode": "driving",
                      "maneuver": {
                        "bearing_after": 90,
                        "location": [80.2707, 13.0827],
                        "type": "depart",
                        "bearing_before": 0,
                        "instruction": "Head east"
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
    fun `stale route response is discarded after cancelActiveRequest`() {
        val requestStarted = CountDownLatch(1)
        val allowResponse = CountDownLatch(1)

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                requestStarted.countDown()
                allowResponse.await(2, TimeUnit.SECONDS)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(buildSampleDirectionsJson(1234.0).toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val service = ValhallaRoutingService(
            valhallaUrl = "https://valhalla.test/route",
            language = "en",
            client = client
        )

        val deliveredRoutes = CopyOnWriteArrayList<DirectionsRoute>()
        val deliveredErrors = CopyOnWriteArrayList<Throwable>()

        val genId = service.requestRoute(
            origin = Position(longitude = 80.2707, latitude = 13.0827),
            destination = Position(longitude = 80.2800, latitude = 13.0900),
            onSuccess = { deliveredRoutes.add(it) },
            onError = { deliveredErrors.add(it) }
        )

        assertTrue(requestStarted.await(2, TimeUnit.SECONDS))
        assertTrue(service.isCurrentGeneration(genId))

        // Simulate pressing the clear trash button while the HTTP call is in-flight
        service.cancelActiveRequest()
        assertFalse(service.isCurrentGeneration(genId))

        // Allow the in-flight HTTP response to complete afterwards
        allowResponse.countDown()
        Thread.sleep(250)

        assertTrue("Cleared destination must not deliver stale routes", deliveredRoutes.isEmpty())
        assertTrue("Cleared destination must not deliver cancellation errors", deliveredErrors.isEmpty())
    }

    @Test
    fun `superseded destination response cannot overwrite newer destination route`() {
        val callCounter = AtomicInteger(0)
        val firstRequestStarted = CountDownLatch(1)
        val releaseFirstRequest = CountDownLatch(1)
        val secondCompleted = CountDownLatch(1)
        val firstCompletedGrace = CountDownLatch(1)

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val index = callCounter.incrementAndGet()
                if (index == 1) {
                    firstRequestStarted.countDown()
                    releaseFirstRequest.await(2, TimeUnit.SECONDS)
                    try {
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(buildSampleDirectionsJson(111.0).toResponseBody("application/json".toMediaType()))
                            .build()
                    } finally {
                        firstCompletedGrace.countDown()
                    }
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(buildSampleDirectionsJson(222.0).toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val service = ValhallaRoutingService(
            valhallaUrl = "https://valhalla.test/route",
            language = "en",
            client = client
        )

        val deliveredDistances = CopyOnWriteArrayList<Double>()

        val firstGen = service.requestRoute(
            origin = Position(longitude = 80.2707, latitude = 13.0827),
            destination = Position(longitude = 80.2800, latitude = 13.0900),
            onSuccess = { deliveredDistances.add(it.distance) },
            onError = {}
        )

        assertTrue(firstRequestStarted.await(2, TimeUnit.SECONDS))

        // Rapidly select a second destination before first response returns
        val secondGen = service.requestRoute(
            origin = Position(longitude = 80.2707, latitude = 13.0827),
            destination = Position(longitude = 80.2900, latitude = 13.1000),
            onSuccess = {
                deliveredDistances.add(it.distance)
                secondCompleted.countDown()
            },
            onError = {}
        )

        assertFalse(service.isCurrentGeneration(firstGen))
        assertTrue(service.isCurrentGeneration(secondGen))
        assertTrue(secondCompleted.await(2, TimeUnit.SECONDS))

        // Now let the first HTTP call complete late
        releaseFirstRequest.countDown()
        assertTrue(firstCompletedGrace.await(2, TimeUnit.SECONDS))
        Thread.sleep(150)

        assertEquals(listOf(222.0), deliveredDistances.toList())
    }
}
