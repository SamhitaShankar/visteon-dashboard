package org.maplibre.navigation.android.example.visteon.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.location.Location
import android.os.Bundle
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.engine.LocationEngineCallback
import org.maplibre.android.location.engine.LocationEngineRequest
import org.maplibre.android.location.engine.LocationEngineResult
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.location.permissions.PermissionsManager
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.OnMapReadyCallback
import org.maplibre.android.maps.Style
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.FragmentVisteonNavigationBinding
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.route.ValhallaRoutingService
import org.maplibre.navigation.android.example.visteon.search.PhotonSearchService
import org.maplibre.navigation.android.example.visteon.search.VisteonSearchAdapter
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Redesigned Day 6A Navigation tab retaining Photon search, Valhalla routing,
 * request generation-ID cancellation, manual map-tap selection, and MapLibre
 * turn-by-turn voice guidance launch.
 */
class VisteonNavigationFragment :
    Fragment(),
    OnMapReadyCallback,
    MapLibreMap.OnMapClickListener {

    private var _binding: FragmentVisteonNavigationBinding? = null
    private val binding get() = _binding!!

    private var mapLibreMap: MapLibreMap? = null
    private var navigationMapRoute: NavigationMapRoute? = null
    private var route: DirectionsRoute? = null
    private var destination: Position? = null
    private var selectedDestinationTitle: String = "Selected location"

    private val language = Locale.getDefault().language
    private val photonSearchService = PhotonSearchService()
    private lateinit var searchAdapter: VisteonSearchAdapter
    private var searchDebounceJob: Job? = null
    private var isProgrammaticTextChange = false
    private var currentSearchRequestId = 0L
    private val routeGenerationId = AtomicLong(0L)
    private var isUpdatingDevSwitch = false
    private var locationComponentInitialized = false
    private var pendingRouteAwaitingLocation = false
    private var registeredLocationCallback: LocationEngineCallback<LocationEngineResult>? = null

    private val previewRoutingService: ValhallaRoutingService by lazy {
        ValhallaRoutingService(
            valhallaUrl = getString(R.string.valhalla_url),
            language = language,
            userAgent = "Visteon Navigation Companion"
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVisteonNavigationBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.getMapAsync(this)

        setupSearchControls()

        binding.btnPreviewClearRoute.setOnClickListener { clearDestinationSelection() }
        binding.btnPlanRecenter.setOnClickListener { recenterToCurrentLocation() }

        binding.simulateRouteSwitch.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingDevSwitch) {
                VisteonAppPreferences.setSimulateNavigationEnabled(checked)
            }
        }

        binding.btnNavTabResume.setOnClickListener {
            if (!VisteonNavigationBridge.resumeActiveNavigation(requireContext())) {
                Toast.makeText(requireContext(), "No active navigation session", Toast.LENGTH_SHORT).show()
            }
        }

        binding.startRouteButton.setOnClickListener {
            if (VisteonNavigationBridge.hasActiveNavigationSession()) {
                Toast.makeText(
                    requireContext(),
                    "Navigation is already active. Resume or end the active trip first.",
                    Toast.LENGTH_SHORT
                ).show()
                VisteonNavigationBridge.resumeActiveNavigation(requireContext())
                return@setOnClickListener
            }
            val activeRoute = route ?: return@setOnClickListener
            val ctx = context ?: return@setOnClickListener
            if (!PermissionsManager.areLocationPermissionsGranted(ctx)) {
                Toast.makeText(ctx, "Location permission is required to start navigation.", Toast.LENGTH_SHORT).show()
                recenterToCurrentLocation()
                return@setOnClickListener
            }
            val userLocation = getValidLastKnownLocation()
            if (userLocation == null) {
                Toast.makeText(ctx, "Current location unavailable. Waiting for GPS fix...", Toast.LENGTH_SHORT).show()
                requestLocationFixForPendingRoute()
                return@setOnClickListener
            }

            val simEnabled = VisteonAppPreferences.settings.value.effectiveSimulateNavigation
            val options = NavigationLauncherOptions.builder()
                .directionsRoute(activeRoute)
                .shouldSimulateRoute(simEnabled)
                .initialMapCameraPosition(
                    CameraPosition.Builder()
                        .target(LatLng(userLocation.latitude, userLocation.longitude, userLocation.altitude))
                        .build()
                )
                .lightThemeResId(R.style.TestNavigationViewLight)
                .darkThemeResId(R.style.TestNavigationViewDark)
                .build()

            VisteonNavigationBridge.prepareSession(
                context = requireContext(),
                isSimulated = simEnabled,
                destinationName = selectedDestinationTitle,
                destinationLat = destination?.latitude,
                destinationLon = destination?.longitude,
                valhallaUrl = getString(R.string.valhalla_url),
                language = language,
                initialRoute = activeRoute,
                originLat = userLocation.latitude,
                originLon = userLocation.longitude
            )
            MapLibreNavigationActivity.setCustomProgressChangeListener(VisteonNavigationBridge)
            MapLibreNavigationActivity.setCustomMilestoneEventListener(VisteonNavigationBridge)
            MapLibreNavigationActivity.setCustomNavigationListener(VisteonNavigationBridge)
            MapLibreNavigationActivity.setCustomRouteListener(VisteonNavigationBridge)
            NavigationLauncher.startNavigation(requireActivity(), options)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonAppPreferences.settings.collect { appSettings ->
                        binding.simulateRouteSwitch.visibility =
                            if (appSettings.developerModeEnabled) View.VISIBLE else View.GONE
                        isUpdatingDevSwitch = true
                        try {
                            binding.simulateRouteSwitch.isChecked = appSettings.effectiveSimulateNavigation
                        } finally {
                            isUpdatingDevSwitch = false
                        }
                    }
                }
                launch {
                    VisteonNavigationBridge.navigationState.collect { nav ->
                        val activeSession = nav.isNavigating && VisteonNavigationBridge.hasActiveNavigationSession()
                        if (activeSession) {
                            binding.cardResumeActiveTrip.visibility = View.VISIBLE
                            binding.tvNavTabActiveDest.text = nav.destinationName ?: "Active Navigation"
                            val meta = listOfNotNull(nav.formattedRouteDistance, nav.formattedRouteDuration)
                                .joinToString(" • ")
                            binding.tvNavTabActiveMeta.text = meta.ifBlank { "Tap Resume to return to guidance" }
                            binding.startRouteLayout.visibility = View.GONE
                            binding.startRouteButton.isEnabled = false
                        } else {
                            binding.cardResumeActiveTrip.visibility = View.GONE
                            if (route != null) {
                                binding.startRouteLayout.visibility = View.VISIBLE
                                binding.startRouteButton.isEnabled = true
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onMapReady(mapLibreMap: MapLibreMap) {
        this.mapLibreMap = mapLibreMap
        val isSysDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val styleUri = if (VisteonAppPreferences.isDarkEffective(isSysDark)) {
            getString(R.string.map_style_dark)
        } else {
            getString(R.string.map_style_light)
        }
        mapLibreMap.setStyle(Style.Builder().fromUri(styleUri)) { style ->
            if (_binding == null) return@setStyle
            if (PermissionsManager.areLocationPermissionsGranted(requireContext())) {
                enableLocationComponent(mapLibreMap, style)
            }
            navigationMapRoute = NavigationMapRoute(binding.mapView, mapLibreMap)
            mapLibreMap.addOnMapClickListener(this)
            if (pendingRouteAwaitingLocation && destination != null && route == null) {
                calculateRoute()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun getValidLastKnownLocation(): Location? {
        val ctx = context ?: return null
        if (!PermissionsManager.areLocationPermissionsGranted(ctx)) return null
        if (!ensureLocationComponentEnabled()) return null
        val map = mapLibreMap ?: return null
        val loc = runCatching { map.locationComponent.lastKnownLocation }.getOrNull() ?: return null
        return loc.takeIf { isValidRecenterCoordinate(it.latitude, it.longitude) }
    }

    @SuppressLint("MissingPermission")
    private fun requestLocationFixForPendingRoute() {
        val ctx = context ?: return
        if (!PermissionsManager.areLocationPermissionsGranted(ctx)) return
        if (!ensureLocationComponentEnabled()) return
        val engine = runCatching { mapLibreMap?.locationComponent?.locationEngine }.getOrNull() ?: return
        if (registeredLocationCallback != null) return

        val callback = object : LocationEngineCallback<LocationEngineResult> {
            override fun onSuccess(result: LocationEngineResult?) {
                val loc = result?.lastLocation ?: return
                if (!isValidRecenterCoordinate(loc.latitude, loc.longitude)) return
                clearPendingLocationCallback()
                if (_binding != null && pendingRouteAwaitingLocation && destination != null && route == null) {
                    calculateRoute()
                }
            }

            override fun onFailure(exception: Exception) {
                Timber.d(exception, "Awaiting valid location fix failed")
            }
        }
        registeredLocationCallback = callback
        val req = LocationEngineRequest.Builder(1000L)
            .setPriority(LocationEngineRequest.PRIORITY_HIGH_ACCURACY)
            .setFastestInterval(500L)
            .build()
        runCatching { engine.requestLocationUpdates(req, callback, Looper.getMainLooper()) }
    }

    private fun clearPendingLocationCallback() {
        val cb = registeredLocationCallback ?: return
        registeredLocationCallback = null
        val engine = if (locationComponentInitialized) {
            runCatching { mapLibreMap?.locationComponent?.locationEngine }.getOrNull()
        } else {
            null
        }
        if (engine != null) {
            runCatching { engine.removeLocationUpdates(cb) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableLocationComponent(map: MapLibreMap, style: Style) {
        runCatching {
            val lc = map.locationComponent
            if (!locationComponentInitialized) {
                lc.activateLocationComponent(
                    LocationComponentActivationOptions.builder(requireContext(), style).build()
                )
                lc.isLocationComponentEnabled = true
                lc.cameraMode = CameraMode.TRACKING_GPS_NORTH
                lc.renderMode = RenderMode.NORMAL
                locationComponentInitialized = true
            }
        }
    }

    private fun ensureLocationComponentEnabled(): Boolean {
        val map = mapLibreMap ?: return false
        val style = map.style ?: return false
        if (!locationComponentInitialized && PermissionsManager.areLocationPermissionsGranted(requireContext())) {
            enableLocationComponent(map, style)
        }
        return locationComponentInitialized
    }

    private fun recenterToCurrentLocation() {
        val ctx = context ?: return
        if (!PermissionsManager.areLocationPermissionsGranted(ctx)) {
            val main = activity as? VisteonMainActivity
            if (main != null) {
                main.requestLocationPermissions { granted ->
                    if (granted && _binding != null && ensureLocationComponentEnabled()) {
                        binding.mapView.post {
                            if (_binding != null) centerCameraOnLastKnownLocation()
                        }
                    }
                }
            } else {
                PermissionsManager(object : org.maplibre.android.location.permissions.PermissionsListener {
                    override fun onExplanationNeeded(permissionsToExplain: MutableList<String>?) {}
                    override fun onPermissionResult(granted: Boolean) {
                        if (granted && _binding != null) {
                            ensureLocationComponentEnabled()
                            centerCameraOnLastKnownLocation()
                        }
                    }
                }).requestLocationPermissions(requireActivity())
            }
            return
        }

        ensureLocationComponentEnabled()
        centerCameraOnLastKnownLocation()
    }

    @SuppressLint("MissingPermission")
    private fun centerCameraOnLastKnownLocation() {
        val map = mapLibreMap
        val loc = getValidLastKnownLocation()

        if (map == null || loc == null) {
            Toast.makeText(requireContext(), "Current location unavailable", Toast.LENGTH_SHORT).show()
            return
        }

        val targetZoom = resolveRecenterZoom(map.cameraPosition.zoom)
        val position = CameraPosition.Builder()
            .target(LatLng(loc.latitude, loc.longitude))
            .zoom(targetZoom)
            .build()
        map.animateCamera(CameraUpdateFactory.newCameraPosition(position), CAMERA_RECENTER_DURATION_MS)
    }

    override fun onMapClick(point: LatLng): Boolean {
        val label = "Map location (${String.format(Locale.US, "%.4f, %.4f", point.latitude, point.longitude)})"
        isProgrammaticTextChange = true
        binding.etSearchQuery.setText(label)
        isProgrammaticTextChange = false
        binding.ivClearSearch.visibility = View.VISIBLE
        selectDestinationLocation(point, label)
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

        mapLibreMap?.let { map ->
            map.markers.forEach { map.removeMarker(it) }
            map.addMarker(MarkerOptions().position(point).title(title))
            map.animateCamera(CameraUpdateFactory.newLatLng(point))
        }

        destination = Position(longitude = point.longitude, latitude = point.latitude, altitude = point.altitude)
        binding.ivClearSearch.visibility = View.VISIBLE
        hideSearchResults()
        hideSoftKeyboard()
        calculateRoute()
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
        pendingRouteAwaitingLocation = false
        clearPendingLocationCallback()

        mapLibreMap?.let { map ->
            map.markers.forEach { map.removeMarker(it) }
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

    private fun setupSearchControls() {
        searchAdapter = VisteonSearchAdapter { selected ->
            val fullDisplay = if (selected.description.isNotBlank() && !selected.description.startsWith("(")) {
                "${selected.name}, ${selected.description}"
            } else {
                selected.name
            }
            isProgrammaticTextChange = true
            binding.etSearchQuery.setText(fullDisplay)
            binding.etSearchQuery.setSelection(fullDisplay.length)
            isProgrammaticTextChange = false

            selectDestinationLocation(LatLng(selected.latitude, selected.longitude), selected.name)
        }

        binding.rvSearchResults.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = searchAdapter
        }

        binding.ivClearSearch.setOnClickListener { clearDestinationSelection() }

        binding.etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideSoftKeyboard()
                val query = binding.etSearchQuery.text.toString().trim()
                if (query.length >= 3) performSearch(query)
                true
            } else false
        }

        binding.etSearchQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (isProgrammaticTextChange) return
                val query = s?.toString()?.trim() ?: ""
                binding.ivClearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE

                searchDebounceJob?.cancel()
                if (query.length < 3) {
                    hideSearchResults()
                    return
                }
                searchDebounceJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(450L)
                    performSearch(query)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun performSearch(query: String) {
        val lastLocation = getValidLastKnownLocation()
        val lat = lastLocation?.latitude
        val lon = lastLocation?.longitude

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

        viewLifecycleOwner.lifecycleScope.launch {
            val result = photonSearchService.search(query, lat, lon)
            if (requestId != currentSearchRequestId || _binding == null) return@launch
            binding.searchProgressBar.visibility = View.GONE

            result.onSuccess { results ->
                if (results.isEmpty()) {
                    binding.rvSearchResults.visibility = View.GONE
                    binding.tvSearchStatus.text = "No destinations found for \"$query\""
                    binding.tvSearchStatus.visibility = View.VISIBLE
                } else {
                    searchAdapter.submitList(results)
                    binding.rvSearchResults.visibility = View.VISIBLE
                    binding.tvSearchStatus.visibility = View.GONE
                }
            }.onFailure { ex ->
                if (ex is java.util.concurrent.CancellationException) return@onFailure
                binding.rvSearchResults.visibility = View.GONE
                binding.tvSearchStatus.text = when {
                    ex is java.net.SocketTimeoutException -> "Search timed out. Please try again."
                    ex is java.net.UnknownHostException -> "No internet connection. Check network."
                    ex is IOException && ex.message?.contains("429") == true -> "Too many searches. Please wait."
                    else -> "Unable to find destination. Check connection."
                }
                binding.tvSearchStatus.visibility = View.VISIBLE
            }
        }
    }

    private fun calculateRoute() {
        cancelPendingRouteCalculation()
        val currentDest = destination ?: return
        val ctx = context ?: return
        val hasPerm = PermissionsManager.areLocationPermissionsGranted(ctx)
        val userLocation = getValidLastKnownLocation()
        if (!hasPerm || userLocation == null) {
            pendingRouteAwaitingLocation = true
            binding.tvPreviewDestName.text = selectedDestinationTitle
            binding.tvPreviewRouteStats.text = if (!hasPerm) {
                "Location permission required to calculate route"
            } else {
                "Current location unavailable — waiting for GPS fix"
            }
            binding.startRouteLayout.visibility = View.VISIBLE
            binding.startRouteButton.isEnabled = false
            if (hasPerm) {
                requestLocationFixForPendingRoute()
            }
            return
        }
        pendingRouteAwaitingLocation = false
        clearPendingLocationCallback()
        binding.startRouteLayout.visibility = View.GONE
        val origin = Position(longitude = userLocation.longitude, latitude = userLocation.latitude, altitude = userLocation.altitude)
        if (distance(origin, currentDest).inMeters < 50) {
            Toast.makeText(requireContext(), "Destination is too close (< 50 m)", Toast.LENGTH_SHORT).show()
            return
        }

        val requestGen = routeGenerationId.incrementAndGet()
        binding.tvPreviewDestName.text = selectedDestinationTitle
        binding.tvPreviewRouteStats.text = "Calculating route..."
        binding.startRouteLayout.visibility = View.VISIBLE
        binding.startRouteButton.isEnabled = false

        previewRoutingService.requestRoute(
            origin = origin,
            destination = currentDest,
            onSuccess = { computedRoute ->
                activity?.runOnUiThread {
                    if (_binding == null || requestGen != routeGenerationId.get() || destination != currentDest) {
                        return@runOnUiThread
                    }
                    route = computedRoute
                    navigationMapRoute?.addRoutes(listOf(computedRoute))
                    val distKm = computedRoute.distance / 1000.0
                    val durMin = Math.round(computedRoute.duration / 60.0)
                    val etaTime = SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(Date(System.currentTimeMillis() + (computedRoute.duration * 1000).toLong()))
                    binding.tvPreviewDestName.text = selectedDestinationTitle
                    binding.tvPreviewRouteStats.text =
                        String.format(Locale.US, "%.1f km • %d min • ETA %s", distKm, durMin, etaTime)
                    val activeSession = VisteonNavigationBridge.hasActiveNavigationSession()
                    binding.startRouteButton.isEnabled = !activeSession
                    binding.startRouteLayout.visibility = if (activeSession) View.GONE else View.VISIBLE
                }
            },
            onError = { error ->
                Timber.e(error, "Preview route failed (gen=%d)", requestGen)
                activity?.runOnUiThread {
                    if (_binding == null || requestGen != routeGenerationId.get()) return@runOnUiThread
                    binding.tvPreviewRouteStats.text = "Route calculation failed"
                    binding.startRouteButton.isEnabled = false
                }
            }
        )
    }

    private fun hideSearchResults() {
        binding.rvSearchResults.visibility = View.GONE
        binding.searchProgressBar.visibility = View.GONE
        binding.searchFooterLayout.visibility = View.GONE
    }

    private fun hideSoftKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearchQuery.windowToken, 0)
    }

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        if (PermissionsManager.areLocationPermissionsGranted(requireContext())) {
            ensureLocationComponentEnabled()
            if (pendingRouteAwaitingLocation && destination != null && route == null) {
                if (getValidLastKnownLocation() != null) {
                    calculateRoute()
                } else {
                    requestLocationFixForPendingRoute()
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        clearPendingLocationCallback()
        binding.mapView.onPause()
    }

    override fun onStop() {
        super.onStop()
        binding.mapView.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        binding.mapView.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) {
            binding.mapView.onSaveInstanceState(outState)
        }
    }

    override fun onDestroyView() {
        searchDebounceJob?.cancel()
        photonSearchService.cancelActiveSearch()
        cancelPendingRouteCalculation()
        pendingRouteAwaitingLocation = false
        clearPendingLocationCallback()
        locationComponentInitialized = false
        mapLibreMap?.removeOnMapClickListener(this)
        binding.mapView.onDestroy()
        _binding = null
        super.onDestroyView()
    }

    companion object {
        internal const val DEFAULT_RECENTER_ZOOM = 15.5
        private const val CAMERA_RECENTER_DURATION_MS = 500

        internal fun isValidRecenterCoordinate(latitude: Double, longitude: Double): Boolean {
            if (!latitude.isFinite() || !longitude.isFinite()) return false
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return false
            if (latitude == 0.0 && longitude == 0.0) return false
            return true
        }

        internal fun resolveRecenterZoom(currentZoom: Double): Double {
            return if (currentZoom.isFinite() && currentZoom > DEFAULT_RECENTER_ZOOM) {
                currentZoom
            } else {
                DEFAULT_RECENTER_ZOOM
            }
        }
    }
}
