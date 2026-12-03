package org.maplibre.navigation.android.example

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponent
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.OnMapReadyCallback
import org.maplibre.android.maps.Style
import org.maplibre.navigation.android.example.databinding.ActivityNavigationUiBinding
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsActivity
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.route.ValhallaRoutingService
import org.maplibre.navigation.android.example.visteon.search.PhotonSearchService
import org.maplibre.navigation.android.example.visteon.search.VisteonSearchAdapter
import org.maplibre.navigation.android.navigation.ui.v5.MapLibreNavigationActivity
import org.maplibre.navigation.android.navigation.ui.v5.NavigationLauncher
import org.maplibre.navigation.android.navigation.ui.v5.NavigationLauncherOptions
import org.maplibre.navigation.android.navigation.ui.v5.route.NavigationMapRoute
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.spatialk.geojson.Position
import org.maplibre.spatialk.turf.measurement.distance
import org.maplibre.spatialk.units.extensions.inMeters
import timber.log.Timber
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class ValhallaNavigationActivity :
    AppCompatActivity(),
    OnMapReadyCallback,
    MapLibreMap.OnMapClickListener {
    private lateinit var mapLibreMap: MapLibreMap

    // Navigation related variables
    private var language = Locale.getDefault().language
    private var route: DirectionsRoute? = null
    private var navigationMapRoute: NavigationMapRoute? = null
    private var destination: Position? = null
    private var locationComponent: LocationComponent? = null

    private lateinit var binding: ActivityNavigationUiBinding

    private var simulateRoute = false

    // Visteon Photon Search & Route Preview
    private val photonSearchService = PhotonSearchService()
    private lateinit var searchAdapter: VisteonSearchAdapter
    private var searchDebounceJob: Job? = null
    private var isProgrammaticTextChange = false
    private var selectedDestinationTitle: String = "Selected location"
    private var currentSearchRequestId = 0L
    private val routeGenerationId = AtomicLong(0L)
    private val previewRoutingService: ValhallaRoutingService by lazy {
        ValhallaRoutingService(
            valhallaUrl = getString(R.string.valhalla_url),
            language = language,
            userAgent = "MapLibre Android Navigation SDK Demo App"
        )
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        binding = ActivityNavigationUiBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.mapView.apply {
            onCreate(savedInstanceState)
            getMapAsync(this@ValhallaNavigationActivity)
        }

        binding.startRouteButton.setOnClickListener {
            route?.let { route ->
                val userLocation = mapLibreMap.locationComponent.lastKnownLocation ?: return@let
                val options = NavigationLauncherOptions.builder()
                    .directionsRoute(route)
                    .shouldSimulateRoute(simulateRoute)
                    .initialMapCameraPosition(
                        CameraPosition.Builder()
                            .target(LatLng(userLocation.latitude, userLocation.longitude, userLocation.altitude)).build()
                    )
                    .lightThemeResId(R.style.TestNavigationViewLight)
                    .darkThemeResId(R.style.TestNavigationViewDark)
                    .build()
                val destLat = destination?.latitude
                val destLon = destination?.longitude
                VisteonNavigationBridge.prepareSession(
                    this@ValhallaNavigationActivity,
                    simulateRoute,
                    selectedDestinationTitle,
                    destLat,
                    destLon,
                    getString(R.string.valhalla_url),
                    language
                )
                MapLibreNavigationActivity.setCustomProgressChangeListener(VisteonNavigationBridge)
                MapLibreNavigationActivity.setCustomMilestoneEventListener(VisteonNavigationBridge)
                MapLibreNavigationActivity.setCustomNavigationListener(VisteonNavigationBridge)
                MapLibreNavigationActivity.setCustomRouteListener(VisteonNavigationBridge)
                NavigationLauncher.startNavigation(this@ValhallaNavigationActivity, options)
            }
        }

        binding.simulateRouteSwitch.setOnCheckedChangeListener { _, checked ->
            simulateRoute = checked
        }

        setupDestinationSearch()
        setupDashboardConnectionChip()
    }

    private fun setupDashboardConnectionChip() {
        binding.chipMapBtStatusContainer.setOnClickListener {
            val intent = Intent(this, VisteonBleDiagnosticsActivity::class.java)
            intent.putExtra(VisteonBleDiagnosticsActivity.EXTRA_INITIAL_TAB, 0)
            startActivity(intent)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VisteonCommCoordinator.uiState.collect { ui ->
                    val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
                    val isReady = if (isClassic) {
                        ui.classicState.connectionState == DashboardConnectionState.READY
                    } else {
                        ui.bleState.connectionState == BleConnectionState.READY
                    }
                    val peerName = if (isClassic) ui.classicState.selectedDeviceName else ui.bleState.connectedDeviceName
                    if (isReady) {
                        binding.chipMapBtStatus.text = "Connected • ${peerName ?: "Dashboard"}"
                        binding.chipMapBtStatus.setTextColor(Color.parseColor("#15803D"))
                        binding.ivMapBtIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#15803D"))
                    } else {
                        binding.chipMapBtStatus.text = "Dashboard Disconnected"
                        binding.chipMapBtStatus.setTextColor(Color.parseColor("#475569"))
                        binding.ivMapBtIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#64748B"))
                    }
                }
            }
        }
    }

    private fun cancelPendingRouteCalculation() {
        routeGenerationId.incrementAndGet()
        previewRoutingService.cancelActiveRequest()
    }

    private fun clearDestinationSelection() {
        currentSearchRequestId++
        searchDebounceJob?.cancel()
        photonSearchService.cancelActiveSearch()
        cancelPendingRouteCalculation()

        if (::mapLibreMap.isInitialized) {
            mapLibreMap.markers.forEach { mapLibreMap.removeMarker(it) }
        }
        destination = null
        route = null
        selectedDestinationTitle = "Selected location"
        binding.startRouteLayout.visibility = View.GONE

        isProgrammaticTextChange = true
        binding.etSearchQuery.setText("")
        isProgrammaticTextChange = false
        binding.ivClearSearch.visibility = View.GONE
        binding.tvSearchStatus.visibility = View.GONE
        hideSearchResults()

        navigationMapRoute?.removeRoute()
    }

    override fun onMapReady(mapLibreMap: MapLibreMap) {
        this.mapLibreMap = mapLibreMap
        mapLibreMap.setStyle(
            Style.Builder().fromUri(getString(R.string.map_style_light))
        ) { style ->
            enableLocationComponent(style)
            navigationMapRoute = NavigationMapRoute(binding.mapView, mapLibreMap)
            mapLibreMap.addOnMapClickListener(this)

            Snackbar.make(
                findViewById(R.id.container),
                "Tap map to place destination",
                Snackbar.LENGTH_LONG,
            ).show()
        }
    }

    @SuppressWarnings("MissingPermission")
    private fun enableLocationComponent(style: Style) {
        // Get an instance of the component
        locationComponent = mapLibreMap.locationComponent

        locationComponent?.let {
            // Activate with a built LocationComponentActivationOptions object
            it.activateLocationComponent(
                LocationComponentActivationOptions.builder(this, style).build(),
            )

            // Enable to make component visible
            it.isLocationComponentEnabled = true

            // Set the component's camera mode
            it.cameraMode = CameraMode.TRACKING_GPS_NORTH

            // Set the component's render mode
            it.renderMode = RenderMode.NORMAL
        }
    }

    override fun onMapClick(point: LatLng): Boolean {
        selectedDestinationTitle = "Map location (${String.format(Locale.US, "%.4f, %.4f", point.latitude, point.longitude)})"
        isProgrammaticTextChange = true
        binding.etSearchQuery.setText(selectedDestinationTitle)
        isProgrammaticTextChange = false
        binding.ivClearSearch.visibility = View.VISIBLE
        selectDestinationLocation(point, selectedDestinationTitle)
        return true
    }

    private fun selectDestinationLocation(point: LatLng, title: String) {
        selectedDestinationTitle = title
        currentSearchRequestId++
        searchDebounceJob?.cancel()
        photonSearchService.cancelActiveSearch()
        cancelPendingRouteCalculation()

        route = null
        navigationMapRoute?.removeRoute()
        binding.startRouteLayout.visibility = View.GONE

        if (::mapLibreMap.isInitialized) {
            mapLibreMap.markers.forEach { mapLibreMap.removeMarker(it) }
            mapLibreMap.addMarker(MarkerOptions().position(point).title(title))
            mapLibreMap.animateCamera(CameraUpdateFactory.newLatLng(point))
        }

        destination = Position(longitude = point.longitude, latitude = point.latitude, altitude = point.altitude)
        binding.ivClearSearch.visibility = View.VISIBLE
        hideSearchResults()
        hideSoftKeyboard()
        calculateRoute()
    }

    private fun setupDestinationSearch() {
        searchAdapter = VisteonSearchAdapter { selectedResult ->
            val fullDisplay = if (selectedResult.description.isNotBlank() && !selectedResult.description.startsWith("(")) {
                "${selectedResult.name}, ${selectedResult.description}"
            } else {
                selectedResult.name
            }

            isProgrammaticTextChange = true
            binding.etSearchQuery.setText(fullDisplay)
            binding.etSearchQuery.setSelection(fullDisplay.length)
            isProgrammaticTextChange = false

            val point = LatLng(selectedResult.latitude, selectedResult.longitude)
            selectDestinationLocation(point, selectedResult.name)
        }

        binding.rvSearchResults.apply {
            layoutManager = LinearLayoutManager(this@ValhallaNavigationActivity)
            adapter = searchAdapter
        }

        binding.ivClearSearch.setOnClickListener {
            clearDestinationSelection()
        }

        binding.etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideSoftKeyboard()
                val query = binding.etSearchQuery.text.toString().trim()
                if (query.length >= 3) {
                    performSearch(query)
                }
                true
            } else {
                false
            }
        }

        binding.etSearchQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isProgrammaticTextChange) {
                    return
                }

                val query = s?.toString()?.trim() ?: ""
                binding.ivClearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE

                searchDebounceJob?.cancel()
                if (query.length < 3) {
                    hideSearchResults()
                    return
                }

                // 450ms debounce for responsive typing
                searchDebounceJob = lifecycleScope.launch {
                    delay(450L)
                    performSearch(query)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun performSearch(query: String) {
        val lastLocation = if (::mapLibreMap.isInitialized) {
            mapLibreMap.locationComponent.lastKnownLocation
        } else null

        val lat = lastLocation?.latitude
        val lon = lastLocation?.longitude

        // Immediate check in cache to eliminate delay
        val cached = photonSearchService.getCached(query, lat, lon)
        if (cached != null) {
            binding.searchProgressBar.visibility = View.GONE
            if (cached.isEmpty()) {
                binding.rvSearchResults.visibility = View.GONE
                binding.tvSearchStatus.text = "No destinations found for \"$query\""
                binding.tvSearchStatus.visibility = View.VISIBLE
            } else {
                searchAdapter.submitList(cached)
                binding.rvSearchResults.visibility = View.VISIBLE
                binding.tvSearchStatus.visibility = View.GONE
            }
            binding.searchFooterLayout.visibility = View.VISIBLE
            return
        }

        val requestId = ++currentSearchRequestId

        binding.searchProgressBar.visibility = View.VISIBLE
        binding.tvSearchStatus.text = "Searching..."
        binding.tvSearchStatus.visibility = View.VISIBLE
        binding.searchFooterLayout.visibility = View.VISIBLE

        lifecycleScope.launch {
            val result = photonSearchService.search(query, lat, lon)
            if (requestId != currentSearchRequestId) {
                // Superseded by newer search, ignore result
                return@launch
            }

            binding.searchProgressBar.visibility = View.GONE

            result.onSuccess { searchResults ->
                if (searchResults.isEmpty()) {
                    binding.rvSearchResults.visibility = View.GONE
                    binding.tvSearchStatus.text = "No destinations found for \"$query\""
                    binding.tvSearchStatus.visibility = View.VISIBLE
                } else {
                    searchAdapter.submitList(searchResults)
                    binding.rvSearchResults.visibility = View.VISIBLE
                    binding.tvSearchStatus.visibility = View.GONE
                }
            }.onFailure { exception ->
                if (exception is java.util.concurrent.CancellationException) {
                    return@onFailure
                }
                binding.rvSearchResults.visibility = View.GONE
                val friendlyMessage = when {
                    exception is java.net.SocketTimeoutException ->
                        "Search timed out. Please try again."
                    exception is java.net.UnknownHostException ->
                        "No internet connection. Check your network."
                    exception is IOException && exception.message?.contains("429") == true ->
                        "Too many searches. Please wait a few seconds."
                    exception is IOException && exception.message?.contains("50") == true ->
                        "Search service temporarily unavailable."
                    else ->
                        "Unable to find destination. Please check connection."
                }
                binding.tvSearchStatus.text = friendlyMessage
                binding.tvSearchStatus.visibility = View.VISIBLE
            }
        }
    }

    private fun hideSearchResults() {
        binding.rvSearchResults.visibility = View.GONE
        binding.searchProgressBar.visibility = View.GONE
        binding.searchFooterLayout.visibility = View.GONE
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearchQuery.windowToken, 0)
    }

    private fun calculateRoute() {
        cancelPendingRouteCalculation()
        binding.startRouteLayout.visibility = View.GONE
        val userLocation = mapLibreMap.locationComponent.lastKnownLocation
        val currentDestination = destination
        if (userLocation == null) {
            Timber.d("calculateRoute: User location is null, therefore, origin can't be set.")
            return
        }

        if (currentDestination == null) {
            Timber.d("calculateRoute: destination is null, therefore, destination can't be set.")
            return
        }

        val origin = Position(longitude = userLocation.longitude, latitude = userLocation.latitude, userLocation.altitude)
        if (distance(origin, currentDestination).inMeters < 50) {
            Timber.d("calculateRoute: distance < 50 m")
            binding.startRouteLayout.visibility = View.GONE
            return
        }

        val requestGen = routeGenerationId.incrementAndGet()
        Timber.d("calculateRoute enqueued (gen=%d) origin=%s dest=%s", requestGen, origin, currentDestination)

        previewRoutingService.requestRoute(
            origin = origin,
            destination = currentDestination,
            onSuccess = { computedRoute ->
                runOnUiThread {
                    // Reject stale responses if destination was cleared or changed while in-flight.
                    if (isFinishing || isDestroyed || requestGen != routeGenerationId.get() || destination != currentDestination) {
                        Timber.d("calculateRoute: Discarding stale route response (gen=%d, current=%d)", requestGen, routeGenerationId.get())
                        return@runOnUiThread
                    }
                    this@ValhallaNavigationActivity.route = computedRoute
                    navigationMapRoute?.addRoutes(listOf(computedRoute))
                    binding.startRouteButton.visibility = View.VISIBLE
                    binding.startRouteLayout.visibility = View.VISIBLE
                }
            },
            onError = { error ->
                Timber.e(error, "calculateRoute Failed to get route from ValhallaRouting (gen=%d)", requestGen)
            }
        )
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
    }

    override fun onPause() {
        super.onPause()
        binding.mapView.onPause()
    }

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
    }

    override fun onStop() {
        super.onStop()
        binding.mapView.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        binding.mapView.onLowMemory()
    }

    override fun onDestroy() {
        super.onDestroy()
        searchDebounceJob?.cancel()
        photonSearchService.cancelActiveSearch()
        cancelPendingRouteCalculation()
        if (::mapLibreMap.isInitialized) {
            mapLibreMap.removeOnMapClickListener(this)
        }
        binding.mapView.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.mapView.onSaveInstanceState(outState)
    }
}
