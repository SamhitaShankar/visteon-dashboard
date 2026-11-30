package org.maplibre.navigation.android.example.visteon.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Service for querying Photon geocoder (https://photon.komoot.io/api/).
 * Implements rate limiting (1s minimum interval), in-memory caching, obsolete request cancellation,
 * and error handling.
 */
class PhotonSearchService(
    private val baseUrl: String = "https://photon.komoot.io/api/",
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
) {
    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val cache = object : LinkedHashMap<String, List<VisteonSearchResult>>(20, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<VisteonSearchResult>>?): Boolean {
            return size > 30
        }
    }

    private var activeCall: Call? = null
    private var lastRequestTimeMs = 0L

    fun getCached(query: String, latitude: Double? = null, longitude: Double? = null): List<VisteonSearchResult>? {
        val trimmed = query.trim()
        val cacheKey = "$trimmed|${latitude?.let { "%.2f".format(it) }}|${longitude?.let { "%.2f".format(it) }}"
        synchronized(cache) {
            return cache[cacheKey]
        }
    }

    /**
     * Executes a search query biased towards user's current location if available.
     */
    suspend fun search(
        query: String,
        latitude: Double? = null,
        longitude: Double? = null,
        limit: Int = 8
    ): Result<List<VisteonSearchResult>> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 3) {
            return@withContext Result.success(emptyList())
        }

        val cacheKey = "$trimmed|${latitude?.let { "%.2f".format(it) }}|${longitude?.let { "%.2f".format(it) }}"
        synchronized(cache) {
            cache[cacheKey]?.let {
                return@withContext Result.success(it)
            }
        }

        // Cancel previous active call to avoid stale responses
        activeCall?.cancel()

        // Respect at least 1 second between network requests
        val now = System.currentTimeMillis()
        val timeSinceLast = now - lastRequestTimeMs
        if (timeSinceLast < 1000L) {
            kotlinx.coroutines.delay(1000L - timeSinceLast)
        }

        val httpUrlBuilder = baseUrl.toHttpUrlOrNull()?.newBuilder()
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid base URL: $baseUrl"))

        httpUrlBuilder.addQueryParameter("q", trimmed)
        httpUrlBuilder.addQueryParameter("limit", if (latitude != null && longitude != null) "12" else limit.toString())

        if (latitude != null && longitude != null) {
            httpUrlBuilder.addQueryParameter("lat", latitude.toString())
            httpUrlBuilder.addQueryParameter("lon", longitude.toString())
        }

        val url = httpUrlBuilder.build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "MapLibre-Navigation-Android-Visteon/1.0")
            .build()

        val call = client.newCall(request)
        activeCall = call
        lastRequestTimeMs = System.currentTimeMillis()

        try {
            val response = call.execute()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 429) {
                        return@withContext Result.failure(IOException("Rate limit exceeded (HTTP 429)"))
                    }
                    return@withContext Result.failure(IOException("Photon search failed with code ${resp.code}"))
                }

                val bodyString = resp.body?.string() ?: ""
                var parsedResults = parseFeatures(bodyString)

                if (latitude != null && longitude != null && parsedResults.isNotEmpty()) {
                    parsedResults = rankByProximityAndRelevance(parsedResults, trimmed, latitude, longitude)
                }

                val finalResults = parsedResults.take(limit)

                synchronized(cache) {
                    cache[cacheKey] = finalResults
                }

                Result.success(finalResults)
            }
        } catch (e: IOException) {
            if (call.isCanceled()) {
                // Return empty list if superseded/canceled
                Result.success(emptyList())
            } else {
                Timber.e(e, "Photon search network error")
                Result.failure(e)
            }
        } catch (e: Exception) {
            Timber.e(e, "Photon search unexpected parsing error")
            Result.failure(e)
        } finally {
            if (activeCall == call) {
                activeCall = null
            }
        }
    }

    private fun parseFeatures(jsonString: String): List<VisteonSearchResult> {
        val root = jsonParser.parseToJsonElement(jsonString).jsonObject
        val features = root["features"]?.jsonArray ?: return emptyList()

        val results = mutableListOf<VisteonSearchResult>()
        for (item in features) {
            val featureObj = item.jsonObject
            val geometry = featureObj["geometry"]?.jsonObject
            val coordinates = geometry?.get("coordinates")?.jsonArray
            val lon = coordinates?.getOrNull(0)?.jsonPrimitive?.doubleOrNull
            val lat = coordinates?.getOrNull(1)?.jsonPrimitive?.doubleOrNull

            if (lon == null || lat == null) continue

            val properties = featureObj["properties"]?.jsonObject
            val name = properties?.get("name")?.jsonPrimitive?.content ?: "Unknown place"

            val city = properties?.get("city")?.jsonPrimitive?.content
            val street = properties?.get("street")?.jsonPrimitive?.content
            val houseNumber = properties?.get("housenumber")?.jsonPrimitive?.content
            val state = properties?.get("state")?.jsonPrimitive?.content
            val country = properties?.get("country")?.jsonPrimitive?.content
            val postcode = properties?.get("postcode")?.jsonPrimitive?.content

            val osmKey = properties?.get("osm_key")?.jsonPrimitive?.content
            val osmValue = properties?.get("osm_value")?.jsonPrimitive?.content

            val descParts = mutableListOf<String>()
            if (houseNumber != null && street != null) {
                descParts.add("$houseNumber $street")
            } else if (street != null) {
                descParts.add(street)
            }

            if (city != null) descParts.add(city)
            if (state != null) descParts.add(state)
            if (country != null) descParts.add(country)
            if (postcode != null && descParts.isEmpty()) descParts.add(postcode)

            val description = if (descParts.isNotEmpty()) descParts.joinToString(", ") else "($lat, $lon)"

            results.add(
                VisteonSearchResult(
                    name = name,
                    description = description,
                    latitude = lat,
                    longitude = lon,
                    osmKey = osmKey,
                    osmValue = osmValue
                )
            )
        }
        return results
    }

    /**
     * Ranks candidate results by balancing name prefix/token match and geographic proximity.
     * Prevents distant matches (e.g. Phoenix, Arizona) from outranking local ones (Phoenix Marketcity).
     */
    private fun rankByProximityAndRelevance(
        results: List<VisteonSearchResult>,
        query: String,
        userLat: Double,
        userLon: Double
    ): List<VisteonSearchResult> {
        val qLower = query.lowercase()

        return results.sortedWith(Comparator { a, b ->
            val aName = a.name.lowercase()
            val bName = b.name.lowercase()

            val aStartsWith = aName.startsWith(qLower)
            val bStartsWith = bName.startsWith(qLower)

            // Tier 1: exact prefix match
            if (aStartsWith && !bStartsWith) return@Comparator -1
            if (!aStartsWith && bStartsWith) return@Comparator 1

            // Tier 2: geographic proximity
            val distA = distanceKm(userLat, userLon, a.latitude, a.longitude)
            val distB = distanceKm(userLat, userLon, b.latitude, b.longitude)

            // If one is within 50 km and the other is > 200 km, prioritize local
            if (distA < 50.0 && distB >= 50.0) return@Comparator -1
            if (distB < 50.0 && distA >= 50.0) return@Comparator 1

            if (distA < 200.0 && distB >= 500.0) return@Comparator -1
            if (distB < 200.0 && distA >= 500.0) return@Comparator 1

            // Otherwise, sort by proximity
            distA.compareTo(distB)
        })
    }

    private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0 // Earth radius in km
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
                Math.sin(dLon / 2) * Math.sin(dLon / 2)
        val c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
        return r * c
    }

    fun cancelActiveSearch() {
        activeCall?.cancel()
        activeCall = null
    }
}
