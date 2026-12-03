package org.maplibre.navigation.android.example.visteon.fuel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class PetrolPumpStation(
    val name: String,
    val brand: String? = null,
    val address: String? = null,
    val latitude: Double,
    val longitude: Double,
    val distanceMeters: Double,
    val formattedDistance: String,
    val source: String
)

/**
 * Discovers the nearest available petrol pumps around the phone's GPS coordinates.
 * Primary source: OpenStreetMap Overpass API (`nwr["amenity"="fuel"]`) across reliable mirrors
 * with expanding radius (2 km -> 5 km -> 15 km).
 * Fallback source: Photon API filtered strictly by `osm_tag=amenity:fuel`.
 */
class NearbyPetrolPumpService(
    private val overpassUrls: List<String> = DEFAULT_OVERPASS_URLS,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()
) {
    @Volatile
    private var activeCall: Call? = null

    fun cancelActiveLookup() {
        activeCall?.cancel()
        activeCall = null
    }

    suspend fun findNearbyPetrolPumps(
        latitude: Double,
        longitude: Double,
        maxResults: Int = 5
    ): Result<List<PetrolPumpStation>> = withContext(Dispatchers.IO) {
        cancelActiveLookup()

        var lastError: Throwable? = null
        for (radiusMeters in SEARCH_RADII_METERS) {
            val res = queryOverpass(latitude, longitude, radiusMeters)
            if (res.isSuccess) {
                val stations = res.getOrNull().orEmpty()
                if (stations.isNotEmpty()) {
                    return@withContext Result.success(deduplicateStations(stations).take(maxResults))
                }
            } else {
                lastError = res.exceptionOrNull()
                Timber.w(lastError, "Overpass petrol pump query failed at radius=%dm", radiusMeters)
                break
            }
        }

        // Fallback to Photon strict OSM fuel tag lookup
        val fallback = queryPhotonFuelStations(latitude, longitude)
        if (fallback.isNotEmpty()) {
            return@withContext Result.success(deduplicateStations(fallback).take(maxResults))
        }

        if (lastError != null) {
            Result.failure(lastError)
        } else {
            Result.success(emptyList())
        }
    }

    private fun queryOverpass(
        latitude: Double,
        longitude: Double,
        radiusMeters: Int
    ): Result<List<PetrolPumpStation>> {
        val query = buildOverpassQuery(latitude, longitude, radiusMeters)
        val body = "data=${URLEncoder.encode(query, "UTF-8")}"
        var lastError: Throwable? = null

        for (endpoint in overpassUrls) {
            val request = Request.Builder()
                .url(endpoint)
                .header("User-Agent", "MapLibre-Navigation-Android-Visteon/1.0")
                .post(body.toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaType()))
                .build()

            val call = client.newCall(request)
            activeCall = call
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastError = IOException("Overpass HTTP ${resp.code} from $endpoint")
                        continue
                    }
                    val raw = resp.body?.string().orEmpty()
                    return Result.success(parseOverpassResponse(raw, latitude, longitude))
                }
            } catch (e: IOException) {
                if (call.isCanceled()) return Result.failure(e)
                lastError = e
            }
        }
        return Result.failure(lastError ?: IOException("All Overpass mirrors failed"))
    }

    private fun queryPhotonFuelStations(latitude: Double, longitude: Double): List<PetrolPumpStation> {
        val all = mutableListOf<PetrolPumpStation>()
        all.addAll(queryPhotonEndpoint("https://photon.komoot.io/reverse", latitude, longitude, null))
        if (all.isEmpty()) {
            for (term in listOf("fuel", "petrol", "indian", "bharat", "hp", "shell")) {
                all.addAll(queryPhotonEndpoint("https://photon.komoot.io/api/", latitude, longitude, term))
            }
        }
        return all
            .filter { it.distanceMeters <= MAX_FALLBACK_DISTANCE_METERS }
            .sortedBy { it.distanceMeters }
    }

    private fun queryPhotonEndpoint(
        baseUrl: String,
        latitude: Double,
        longitude: Double,
        query: String?
    ): List<PetrolPumpStation> {
        val urlBuilder = baseUrl.toHttpUrlOrNull()?.newBuilder() ?: return emptyList()
        urlBuilder.addQueryParameter("lat", String.format(Locale.US, "%.6f", latitude))
        urlBuilder.addQueryParameter("lon", String.format(Locale.US, "%.6f", longitude))
        urlBuilder.addQueryParameter("osm_tag", "amenity:fuel")
        urlBuilder.addQueryParameter("limit", "15")
        if (query != null) {
            urlBuilder.addQueryParameter("q", query)
        } else {
            urlBuilder.addQueryParameter("radius", "10")
        }

        val request = Request.Builder()
            .url(urlBuilder.build())
            .header("User-Agent", "MapLibre-Navigation-Android-Visteon/1.0")
            .build()

        val call = client.newCall(request)
        activeCall = call
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                parsePhotonFuelResponse(resp.body?.string().orEmpty(), latitude, longitude)
            }
        } catch (_: IOException) {
            emptyList()
        }
    }

    companion object {
        private val jsonParser = Json { ignoreUnknownKeys = true }
        private val SEARCH_RADII_METERS = listOf(2_000, 5_000, 15_000)
        private const val MAX_FALLBACK_DISTANCE_METERS = 20_000.0
        private val DEFAULT_OVERPASS_URLS = listOf(
            "https://overpass.private.coffee/api/interpreter",
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
            "https://overpass-api.de/api/interpreter"
        )

        fun buildOverpassQuery(latitude: Double, longitude: Double, radiusMeters: Int): String {
            val latStr = String.format(Locale.US, "%.6f", latitude)
            val lonStr = String.format(Locale.US, "%.6f", longitude)
            return "[out:json][timeout:10];(nwr[\"amenity\"=\"fuel\"](around:$radiusMeters,$latStr,$lonStr););out center tags;"
        }

        fun parseOverpassResponse(
            jsonString: String,
            originLat: Double,
            originLon: Double
        ): List<PetrolPumpStation> {
            if (jsonString.isBlank()) return emptyList()
            val root = runCatching { jsonParser.parseToJsonElement(jsonString).jsonObject }.getOrNull()
                ?: return emptyList()
            val elements = root["elements"]?.jsonArray ?: return emptyList()

            val stations = mutableListOf<PetrolPumpStation>()
            for (el in elements) {
                val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
                val coords = extractCoordinates(obj) ?: continue
                val (lat, lon) = coords
                val tags = obj["tags"]?.let { runCatching { it.jsonObject }.getOrNull() }

                val brand = tags?.get("brand")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                val operator = tags?.get("operator")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                val rawName = tags?.get("name")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                val displayName = rawName ?: brand ?: operator ?: "Petrol Pump"
                val address = buildAddress(tags)
                val distMeters = haversineMeters(originLat, originLon, lat, lon)

                stations.add(
                    PetrolPumpStation(
                        name = displayName,
                        brand = brand ?: operator,
                        address = address,
                        latitude = lat,
                        longitude = lon,
                        distanceMeters = distMeters,
                        formattedDistance = formatDistanceMeters(distMeters),
                        source = "overpass"
                    )
                )
            }
            return stations.sortedBy { it.distanceMeters }
        }

        fun parsePhotonFuelResponse(
            jsonString: String,
            originLat: Double,
            originLon: Double
        ): List<PetrolPumpStation> {
            if (jsonString.isBlank()) return emptyList()
            val root = runCatching { jsonParser.parseToJsonElement(jsonString).jsonObject }.getOrNull()
                ?: return emptyList()
            val features = root["features"]?.jsonArray ?: return emptyList()

            val stations = mutableListOf<PetrolPumpStation>()
            for (feature in features) {
                val obj = runCatching { feature.jsonObject }.getOrNull() ?: continue
                val coords = obj["geometry"]?.jsonObject?.get("coordinates")?.jsonArray ?: continue
                if (coords.size < 2) continue
                val lon = coords[0].jsonPrimitive.doubleOrNull ?: continue
                val lat = coords[1].jsonPrimitive.doubleOrNull ?: continue
                val props = obj["properties"]?.let { runCatching { it.jsonObject }.getOrNull() }
                val osmKey = props?.get("osm_key")?.jsonPrimitive?.content
                val osmVal = props?.get("osm_value")?.jsonPrimitive?.content
                if (osmKey != null && osmVal != null && (osmKey != "amenity" || osmVal != "fuel")) {
                    continue
                }
                val name = props?.get("name")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Petrol Pump"
                val address = listOfNotNull(
                    props?.get("street")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() },
                    props?.get("district")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() },
                    props?.get("city")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                ).distinct().joinToString(", ").takeIf { it.isNotEmpty() }
                val dist = haversineMeters(originLat, originLon, lat, lon)

                stations.add(
                    PetrolPumpStation(
                        name = name,
                        brand = null,
                        address = address,
                        latitude = lat,
                        longitude = lon,
                        distanceMeters = dist,
                        formattedDistance = formatDistanceMeters(dist),
                        source = "photon-osm"
                    )
                )
            }
            return stations.sortedBy { it.distanceMeters }
        }

        private fun deduplicateStations(sorted: List<PetrolPumpStation>): List<PetrolPumpStation> {
            val result = mutableListOf<PetrolPumpStation>()
            for (candidate in sorted) {
                val tooClose = result.any {
                    haversineMeters(it.latitude, it.longitude, candidate.latitude, candidate.longitude) < 50.0
                }
                if (!tooClose) result.add(candidate)
            }
            return result
        }

        private fun extractCoordinates(element: JsonObject): Pair<Double, Double>? {
            val lat = element["lat"]?.jsonPrimitive?.doubleOrNull
            val lon = element["lon"]?.jsonPrimitive?.doubleOrNull
            if (lat != null && lon != null) return lat to lon
            val center = element["center"]?.let { runCatching { it.jsonObject }.getOrNull() } ?: return null
            val cLat = center["lat"]?.jsonPrimitive?.doubleOrNull ?: return null
            val cLon = center["lon"]?.jsonPrimitive?.doubleOrNull ?: return null
            return cLat to cLon
        }

        private fun buildAddress(tags: JsonObject?): String? {
            if (tags == null) return null
            val streetLine = listOfNotNull(
                tags["addr:housenumber"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() },
                tags["addr:street"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            ).joinToString(" ").takeIf { it.isNotEmpty() }

            val locality = tags["addr:suburb"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                ?: tags["addr:neighbourhood"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            val city = tags["addr:city"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                ?: tags["addr:town"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }

            return listOfNotNull(streetLine, locality, city)
                .distinct()
                .joinToString(", ")
                .trim()
                .takeIf { it.isNotEmpty() }
                ?: tags["addr:full"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2).pow(2)
            val c = 2 * atan2(sqrt(a), sqrt(1 - a))
            return r * c
        }

        fun formatDistanceMeters(meters: Double): String {
            val clamped = meters.coerceAtLeast(0.0)
            return when {
                clamped < 1000.0 -> "${Math.round(clamped / 10.0) * 10} m"
                clamped < 10_000.0 -> String.format(Locale.US, "%.1f km", clamped / 1000.0)
                else -> "${Math.round(clamped / 1000.0)} km"
            }
        }
    }
}
