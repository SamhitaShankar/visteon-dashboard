package org.maplibre.navigation.android.example.visteon.route

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.maplibre.navigation.core.models.DirectionsResponse
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.navigation.core.models.RouteOptions
import org.maplibre.navigation.core.models.UnitType
import org.maplibre.spatialk.geojson.Position
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Service for requesting routes and reroutes from Valhalla.
 * Handles request building, response parsing, active call tracking, generation invalidation, and cancellation.
 */
class ValhallaRoutingService(
    private val valhallaUrl: String,
    private val language: String,
    private val userAgent: String = "MapLibre-Android-Navigation-Visteon/1.0",
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val requestGeneration = AtomicLong(0L)

    @Volatile
    private var activeCall: Call? = null

    fun currentGeneration(): Long = requestGeneration.get()

    fun isCurrentGeneration(generationId: Long): Boolean = requestGeneration.get() == generationId

    fun cancelActiveRequest(): Long {
        val generation = requestGeneration.incrementAndGet()
        activeCall?.cancel()
        activeCall = null
        return generation
    }

    /**
     * Asynchronously fetch a route from origin to destination.
     * Returns the generation ID assigned to this request so callers can also validate currency.
     */
    fun requestRoute(
        origin: Position,
        destination: Position,
        onSuccess: (DirectionsRoute) -> Unit,
        onError: (Throwable) -> Unit
    ): Long {
        val generationId = cancelActiveRequest()

        val requestBodyJson = buildJsonObject {
            put("format", "osrm")
            put("costing", "auto")
            put("banner_instructions", true)
            put("voice_instructions", true)
            put("language", language)
            putJsonObject("directions_options") {
                put("units", "kilometers")
            }
            putJsonObject("costing_options") {
                putJsonObject("auto") {
                    put("top_speed", 130)
                }
            }
            putJsonArray("locations") {
                addJsonObject {
                    put("lon", origin.longitude)
                    put("lat", origin.latitude)
                    put("type", "break")
                }
                addJsonObject {
                    put("lon", destination.longitude)
                    put("lat", destination.latitude)
                    put("type", "break")
                }
            }
        }.toString()

        val request = Request.Builder()
            .header("User-Agent", userAgent)
            .url(valhallaUrl)
            .post(requestBodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val call = client.newCall(request)
        activeCall = call

        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) {
                if (call.isCanceled() || !isCurrentGeneration(generationId)) {
                    Timber.d("Valhalla request canceled or superseded (gen=%d)", generationId)
                    return
                }
                Timber.e(e, "Valhalla route request failed")
                onError(e)
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                if (call.isCanceled() || !isCurrentGeneration(generationId)) {
                    response.close()
                    Timber.d("Ignoring stale Valhalla response (gen=%d)", generationId)
                    return
                }

                response.use { resp ->
                    if (!resp.isSuccessful) {
                        if (isCurrentGeneration(generationId)) {
                            onError(IOException("Valhalla returned error HTTP ${resp.code}"))
                        }
                        return
                    }

                    try {
                        val bodyString = resp.body?.string() ?: ""
                        val maplibreResponse = DirectionsResponse.fromJson(bodyString)
                        val route = maplibreResponse.routes.firstOrNull()
                        if (route == null) {
                            if (isCurrentGeneration(generationId)) {
                                onError(IOException("No routes found in Valhalla response"))
                            }
                            return
                        }

                        val routeWithOptions = route.copy(
                            routeOptions = RouteOptions(
                                baseUrl = "https://valhalla.routing",
                                profile = "valhalla",
                                user = "valhalla",
                                accessToken = "valhalla",
                                voiceInstructions = true,
                                bannerInstructions = true,
                                voiceUnits = UnitType.METRIC,
                                language = language,
                                coordinates = listOf(origin, destination),
                                requestUuid = "0000-0000-0000-0000"
                            )
                        )
                        if (call.isCanceled() || !isCurrentGeneration(generationId)) {
                            Timber.d("Discarding stale parsed Valhalla route (gen=%d)", generationId)
                            return
                        }
                        onSuccess(routeWithOptions)
                    } catch (e: Exception) {
                        Timber.e(e, "Error parsing Valhalla route response")
                        if (isCurrentGeneration(generationId)) {
                            onError(e)
                        }
                    }
                }
            }
        })

        return generationId
    }
}
