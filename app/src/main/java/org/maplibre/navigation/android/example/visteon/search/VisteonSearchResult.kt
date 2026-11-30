package org.maplibre.navigation.android.example.visteon.search

/**
 * Structured search result item from Photon Geocoding.
 */
data class VisteonSearchResult(
    val name: String,
    val description: String,
    val latitude: Double,
    val longitude: Double,
    val osmKey: String? = null,
    val osmValue: String? = null
)
