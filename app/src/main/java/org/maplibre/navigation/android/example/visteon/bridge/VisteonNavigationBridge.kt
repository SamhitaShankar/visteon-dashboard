package org.maplibre.navigation.android.example.visteon.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.visteon.location.SpeedLimitSource
import org.maplibre.navigation.android.example.visteon.location.VariableSimulationSnapshot
import org.maplibre.navigation.android.example.visteon.location.VariableSpeedRouteSimulator
import org.maplibre.navigation.android.example.visteon.location.VisteonLocationTracker
import org.maplibre.navigation.android.example.visteon.model.VisteonLaneGuidance
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.android.example.visteon.route.PreparedRouteSnapshot
import org.maplibre.navigation.android.example.visteon.route.ValhallaRoutingService
import org.maplibre.navigation.android.example.visteon.route.VisteonRouteProcessor
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences
import org.maplibre.navigation.android.example.visteon.ui.VisteonDiagnosticsOverlay
import org.maplibre.navigation.android.example.visteon.ui.VisteonMainActivity
import org.maplibre.navigation.android.example.visteon.ui.VisteonPrimaryTab
import org.maplibre.navigation.android.navigation.ui.v5.MapLibreNavigationActivity
import org.maplibre.navigation.android.navigation.ui.v5.NavigationView
import org.maplibre.navigation.android.navigation.ui.v5.instruction.turnlane.TurnLaneResolver
import org.maplibre.navigation.android.navigation.ui.v5.listeners.NavigationCustomViewBinder
import org.maplibre.navigation.android.navigation.ui.v5.listeners.NavigationListener
import org.maplibre.navigation.android.navigation.ui.v5.listeners.RouteListener
import org.maplibre.navigation.android.navigation.ui.v5.utils.DistanceFormatter
import org.maplibre.navigation.android.navigation.ui.v5.utils.time.TimeFormatter
import org.maplibre.navigation.core.location.Location
import org.maplibre.navigation.core.milestone.BannerInstructionMilestone
import org.maplibre.navigation.core.milestone.Milestone
import org.maplibre.navigation.core.milestone.MilestoneEventListener
import org.maplibre.navigation.core.models.BannerComponents
import org.maplibre.navigation.core.models.BannerInstructions
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.navigation.core.models.SpeedLimit
import org.maplibre.navigation.core.models.UnitType
import org.maplibre.navigation.core.navigation.MapLibreNavigationOptions
import org.maplibre.navigation.core.routeprogress.ProgressChangeListener
import org.maplibre.navigation.core.routeprogress.RouteProgress
import org.maplibre.navigation.core.utils.RouteUtils
import org.maplibre.geojson.Point
import org.maplibre.spatialk.geojson.Position
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class NavCommandExecutionResult(
    val success: Boolean,
    val code: String,
    val message: String
)

/**
 * Singleton navigation data bridge connecting MapLibre navigation callbacks
 * directly to a reactive StateFlow<VisteonNavigationState>.
 */
object VisteonNavigationBridge : ProgressChangeListener, MilestoneEventListener, NavigationListener, RouteListener, NavigationCustomViewBinder {

    private val _navigationState = MutableStateFlow(VisteonNavigationState.IDLE)
    val navigationState: StateFlow<VisteonNavigationState> = _navigationState.asStateFlow()

    private val _activeRoute = MutableStateFlow<PreparedRouteSnapshot?>(null)
    val activeRoute: StateFlow<PreparedRouteSnapshot?> = _activeRoute.asStateFlow()

    private val _simulationSnapshot = MutableStateFlow(VariableSimulationSnapshot())
    val simulationSnapshot: StateFlow<VariableSimulationSnapshot> = _simulationSnapshot.asStateFlow()

    private val simObserverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var simObserverJob: Job? = null

    @Volatile
    private var activeSimulator: VariableSpeedRouteSimulator? = null

    private val routeUtils = RouteUtils()
    private val sessionSeq = AtomicInteger(1)
    private var distanceFormatter: DistanceFormatter? = null
    private var isSimulating: Boolean = false
    private var lastBannerInstructions: BannerInstructions? = null
    private var appContext: Context? = null

    // Weak references to active navigation components so no Activity/View context leaks
    @Volatile
    private var activeNavigationViewRef: WeakReference<NavigationView>? = null
    @Volatile
    private var activeActivityRef: WeakReference<Activity>? = null
    @Volatile
    private var isLaunchingSession: Boolean = false

    // Authoritative Session & Destination Telemetry
    @Volatile
    private var currentSessionId: String? = null
    @Volatile
    private var currentRouteRevision: Int = 0
    @Volatile
    private var currentOriginLat: Double? = null
    @Volatile
    private var currentOriginLon: Double? = null
    private var currentDestinationName: String? = null
    private var currentDestinationLat: Double? = null
    private var currentDestinationLon: Double? = null

    // Valhalla Rerouting & Session Flags
    private var routingService: ValhallaRoutingService? = null
    @Volatile
    private var isReroutingInFlight: Boolean = false
    @Volatile
    private var hasArrivedFlag: Boolean = false
    private var lastRerouteTimeMs: Long = 0L
    private var lastKnownLocation: Location? = null

    private fun getLiveActivity(): Activity? {
        val activity = activeActivityRef?.get() ?: return null
        if (activity.isFinishing || activity.isDestroyed) {
            return null
        }
        return activity
    }

    /**
     * Authoritative check for whether an active navigation session owns a live UI or launch transition.
     */
    fun hasActiveNavigationSession(): Boolean {
        return _navigationState.value.isNavigating && (isLaunchingSession || getLiveActivity() != null)
    }

    /**
     * Authoritative check for whether the user can resume an existing MapLibreNavigationActivity instance.
     */
    fun hasResumableSession(): Boolean {
        return _navigationState.value.isNavigating && getLiveActivity() != null
    }

    /**
     * Reconciles stored navigation state with the actual Activity lifecycle so any destroyed or
     * orphaned session clears immediately rather than leaving a stale Resume card.
     */
    fun verifySessionHealth(): Boolean {
        if (_navigationState.value.isNavigating && !isLaunchingSession && getLiveActivity() == null) {
            Timber.w("Resetting orphaned navigation session state (no live Activity)")
            resetSession()
            return false
        }
        return _navigationState.value.isNavigating
    }

    /**
     * Pure helper for verifying session validity rules in JVM unit tests.
     */
    internal fun isSessionResumable(
        isNavigating: Boolean,
        isLaunching: Boolean,
        hasLiveActivity: Boolean
    ): Boolean {
        return isNavigating && (hasLiveActivity || isLaunching)
    }

    /**
     * Brings the live [MapLibreNavigationActivity] back to the front without restarting the route.
     * If the activity reference is missing or destroyed, resets the stale session safely.
     */
    fun resumeActiveNavigation(context: Context): Boolean {
        val liveActivity = getLiveActivity()
        if (!_navigationState.value.isNavigating || liveActivity == null) {
            if (_navigationState.value.isNavigating && !isLaunchingSession) {
                Timber.w("Clearing stale navigation session instead of launching an empty activity")
                resetSession()
            }
            return false
        }
        val intent = Intent(context, liveActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    /**
     * Returns the user to [VisteonMainActivity] Home tab without stopping active guidance.
     */
    fun returnToHome(context: Context) {
        val intent = Intent(context, VisteonMainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(VisteonMainActivity.EXTRA_SELECT_TAB, VisteonPrimaryTab.HOME.name)
        }
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /**
     * Prepares the bridge before navigation starts.
     */
    fun prepareSession(
        context: Context,
        isSimulated: Boolean,
        destinationName: String? = null,
        destinationLat: Double? = null,
        destinationLon: Double? = null,
        valhallaUrl: String? = null,
        language: String? = null,
        initialRoute: DirectionsRoute? = null,
        originLat: Double? = null,
        originLon: Double? = null
    ) {
        this.appContext = context.applicationContext
        this.isSimulating = isSimulated
        val now = System.currentTimeMillis()
        this.currentSessionId = "nav-$now-${sessionSeq.getAndIncrement()}"
        this.currentRouteRevision = 0
        this.currentOriginLat = originLat
        this.currentOriginLon = originLon
        this.currentDestinationName = destinationName
        this.currentDestinationLat = destinationLat
        this.currentDestinationLon = destinationLon
        this.isReroutingInFlight = false
        this.hasArrivedFlag = false
        this.lastRerouteTimeMs = 0L
        this.isLaunchingSession = true

        if (valhallaUrl != null) {
            this.routingService = ValhallaRoutingService(
                valhallaUrl = valhallaUrl,
                language = language ?: "en"
            )
        }

        this.distanceFormatter = DistanceFormatter(
            context.applicationContext,
            null,
            UnitType.METRIC,
            MapLibreNavigationOptions.RoundingIncrement.ROUNDING_INCREMENT_FIFTY
        )
        this.lastBannerInstructions = null

        val prepared = if (initialRoute != null) {
            updateAuthoritativeRoute(initialRoute, originLat, originLon, now)
        } else {
            _activeRoute.value = null
            null
        }

        activeSimulator?.stopSimulationLoop()
        simObserverJob?.cancel()
        if (isSimulated) {
            val sim = VariableSpeedRouteSimulator(
                initialRoute = initialRoute,
                sampleSink = { sample -> VisteonLocationTracker.onSimulatorSample(sample) }
            )
            sim.setGpsLossListener { lost ->
                VisteonLocationTracker.setSimulatedGpsLost(lost)
            }
            activeSimulator = sim
            MapLibreNavigationActivity.setCustomLocationEngine(sim)
            simObserverJob = simObserverScope.launch {
                sim.simState.collect { snap -> _simulationSnapshot.value = snap }
            }
        } else {
            activeSimulator = null
            _simulationSnapshot.value = VariableSimulationSnapshot()
            MapLibreNavigationActivity.setCustomLocationEngine(null)
        }

        VisteonLocationTracker.init(context.applicationContext)
        VisteonLocationTracker.updateNavigationContext(
            isNavigating = true,
            isSimulated = isSimulated,
            sessionId = currentSessionId,
            routeId = prepared?.routeId,
            routeRevision = prepared?.revision ?: 0,
            routeTotalDistanceMeters = prepared?.totalDistanceMeters,
            routeDistanceTraveledMeters = if (prepared != null) 0.0 else null,
            routeDistanceRemainingMeters = prepared?.totalDistanceMeters,
            routeProgressFraction = if (prepared != null) 0f else null
        )

        _navigationState.value = VisteonNavigationState(
            isNavigating = true,
            isSimulated = isSimulated,
            sessionId = currentSessionId,
            routeId = prepared?.routeId,
            routeRevision = prepared?.revision ?: 0,
            routeTotalDistanceMeters = prepared?.totalDistanceMeters,
            routeTotalDurationSeconds = prepared?.totalDurationSeconds,
            routeDistanceTraveledMeters = if (prepared != null) 0.0 else null,
            routeProgressFraction = if (prepared != null) 0f else null,
            routeDistanceRemainingMeters = prepared?.totalDistanceMeters,
            routeDurationRemainingSeconds = prepared?.totalDurationSeconds,
            originLatitude = prepared?.originLatitude ?: originLat,
            originLongitude = prepared?.originLongitude ?: originLon,
            destinationName = destinationName,
            destinationLatitude = prepared?.destinationLatitude ?: destinationLat,
            destinationLongitude = prepared?.destinationLongitude ?: destinationLon,
            timestampMs = now
        )
    }

    @Synchronized
    private fun updateAuthoritativeRoute(
        route: DirectionsRoute,
        originLatFallback: Double? = null,
        originLonFallback: Double? = null,
        nowMs: Long = System.currentTimeMillis()
    ): PreparedRouteSnapshot? {
        val sid = currentSessionId ?: "nav-$nowMs-${sessionSeq.getAndIncrement()}".also { currentSessionId = it }
        val normalizedGeom = route.geometry.trim()
        val existing = _activeRoute.value
        if (existing != null && existing.sessionId == sid && existing.polyline == normalizedGeom) {
            return existing
        }
        val nextRev = currentRouteRevision + 1
        val snapshot = VisteonRouteProcessor.prepareFromDirectionsRoute(
            sessionId = sid,
            revision = nextRev,
            route = route,
            destinationName = currentDestinationName,
            destinationLat = currentDestinationLat,
            destinationLon = currentDestinationLon,
            originLatFallback = originLatFallback ?: currentOriginLat,
            originLonFallback = originLonFallback ?: currentOriginLon,
            isSimulated = isSimulating,
            timestampMs = nowMs
        ) ?: return existing

        currentRouteRevision = nextRev
        if (currentOriginLat == null) currentOriginLat = snapshot.originLatitude
        if (currentOriginLon == null) currentOriginLon = snapshot.originLongitude
        _activeRoute.value = snapshot
        return snapshot
    }

    /**
     * Resets the bridge state to IDLE.
     */
    fun resetSession() {
        routingService?.cancelActiveRequest()
        routingService = null
        isReroutingInFlight = false
        hasArrivedFlag = false
        isLaunchingSession = false
        activeNavigationViewRef?.clear()
        activeNavigationViewRef = null
        activeActivityRef?.clear()
        activeActivityRef = null
        lastBannerInstructions = null
        currentSessionId = null
        currentRouteRevision = 0
        currentOriginLat = null
        currentOriginLon = null
        currentDestinationName = null
        currentDestinationLat = null
        currentDestinationLon = null
        lastKnownLocation = null
        simObserverJob?.cancel()
        simObserverJob = null
        activeSimulator?.stopSimulationLoop()
        activeSimulator = null
        _simulationSnapshot.value = VariableSimulationSnapshot()
        MapLibreNavigationActivity.setCustomLocationEngine(null)
        VisteonLocationTracker.updateNavigationContext(
            isNavigating = false,
            isSimulated = false,
            sessionId = null,
            routeId = null,
            routeRevision = 0,
            routeTotalDistanceMeters = null,
            routeDistanceTraveledMeters = null,
            routeDistanceRemainingMeters = null,
            routeProgressFraction = null
        )
        _activeRoute.value = null
        _navigationState.value = VisteonNavigationState.IDLE.copy(
            timestampMs = System.currentTimeMillis()
        )
    }

    fun simSetAutoProfile() {
        activeSimulator?.setAutoDrivingProfile()
    }

    fun simSetTargetSpeedKmh(kmh: Float) {
        activeSimulator?.setManualTargetSpeedKmh(kmh)
    }

    fun simAccelerate(deltaKmh: Float = 15f) {
        activeSimulator?.accelerateBy(deltaKmh)
    }

    fun simBrake(deltaKmh: Float = 15f) {
        activeSimulator?.brakeBy(deltaKmh)
    }

    fun simCruise() {
        activeSimulator?.cruiseAtCurrentSpeed()
    }

    fun simStop() {
        activeSimulator?.stopVehicle()
    }

    fun simReset() {
        activeSimulator?.resetSimulation()
    }

    fun simSetSimulatedSpeedLimitKmh(limitKmh: Float?) {
        activeSimulator?.setSimulatedSpeedLimitKmh(limitKmh)
    }

    fun simTriggerOverspeed(limitKmh: Float? = null, targetKmh: Float? = null, holdMs: Long = 5_000L) {
        val sim = activeSimulator ?: return
        val resolvedLimit = limitKmh ?: sim.simState.value.simulatedSpeedLimitKmh ?: VariableSpeedRouteSimulator.DEFAULT_SIM_SPEED_LIMIT_KMH
        val resolvedTarget = targetKmh ?: maxOf(resolvedLimit + 25f, VariableSpeedRouteSimulator.DEFAULT_OVERSPEED_TARGET_KMH)
        sim.triggerOverspeedScenario(resolvedLimit, resolvedTarget, holdMs)
    }

    fun simTriggerHarshBraking(decelMps2: Float = 5.0f) {
        activeSimulator?.triggerHarshBrakingScenario(decelMps2 = decelMps2)
    }

    fun simTriggerHarshAcceleration(accelMps2: Float = 3.5f) {
        activeSimulator?.triggerHarshAccelerationScenario(accelMps2 = accelMps2)
    }

    fun simTriggerStopAndGo() {
        activeSimulator?.triggerStopAndGoScenario()
    }

    fun simTriggerGpsLossAndRecovery(lossMs: Long = 6_000L) {
        activeSimulator?.triggerGpsLossAndRecoveryScenario(lossDurationMs = lossMs)
    }

    fun simReturnToNormalDriving() {
        activeSimulator?.returnToNormalDriving()
    }

    fun simResetAllScenarios() {
        activeSimulator?.resetAllScenarios()
    }

    override fun onNavigationRunning() {
        isLaunchingSession = false
        _navigationState.value = _navigationState.value.copy(
            isNavigating = true,
            timestampMs = System.currentTimeMillis()
        )
    }

    override fun onCancelNavigation() {
        resetSession()
    }

    override fun onNavigationFinished() {
        resetSession()
    }

    override fun onBindCustomView(container: ViewGroup, lifecycleOwner: LifecycleOwner) {
        VisteonDiagnosticsOverlay(container, lifecycleOwner)
        val homeBtn = container.rootView.findViewById<FloatingActionButton>(R.id.btnReturnHome)
        homeBtn?.let { btn ->
            val ctx = btn.context
            val isSysDark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val dark = VisteonAppPreferences.isDarkEffective(isSysDark)
            val bg = if (dark) ContextCompat.getColor(ctx, R.color.visteon_surface_card) else 0xFFFFFFFF.toInt()
            val fg = if (dark) 0xFFFFFFFF.toInt() else 0xFF0F172A.toInt()
            btn.backgroundTintList = ColorStateList.valueOf(bg)
            btn.imageTintList = ColorStateList.valueOf(fg)
            btn.setOnClickListener { returnToHome(btn.context) }
        }
    }

    override fun onAttachNavigationView(navigationView: NavigationView) {
        this.activeNavigationViewRef = WeakReference(navigationView)
    }

    override fun onAttachNavigationActivity(activity: Activity) {
        this.isLaunchingSession = false
        this.activeActivityRef = WeakReference(activity)
    }

    override fun onDetachNavigationActivity(activity: Activity) {
        val current = activeActivityRef?.get()
        if (current == null || current === activity) {
            activeActivityRef?.clear()
            activeActivityRef = null
            if (_navigationState.value.isNavigating || isLaunchingSession) {
                resetSession()
            }
        }
    }

    override fun onReturnHomeRequested(context: Context) {
        returnToHome(context)
    }

    /**
     * Executes MUTE_NAV / UNMUTE_NAV on the active NavigationView if navigation is running.
     */
    fun requestMuteChange(muted: Boolean): NavCommandExecutionResult {
        if (!_navigationState.value.isNavigating) {
            return NavCommandExecutionResult(
                success = false,
                code = "INVALID_STATE",
                message = "Cannot change mute state when navigation is inactive"
            )
        }
        val navView = activeNavigationViewRef?.get()
            ?: return NavCommandExecutionResult(
                success = false,
                code = "INVALID_STATE",
                message = "No active NavigationView attached"
            )

        val verifiedMuted = executeOnMainThread(navView) { view ->
            val applied = view.setVoiceMuted(muted)
            applied && (view.isVoiceMuted() == muted)
        }
        return if (verifiedMuted) {
            _navigationState.value = _navigationState.value.copy(
                isVoiceMuted = muted,
                timestampMs = System.currentTimeMillis()
            )
            NavCommandExecutionResult(
                success = true,
                code = "OK",
                message = if (muted) "Navigation voice muted (verified)" else "Navigation voice unmuted (verified)"
            )
        } else {
            NavCommandExecutionResult(
                success = false,
                code = "INVALID_STATE",
                message = "Navigation engine is not actively running"
            )
        }
    }

    /**
     * Executes STOP_NAV on the active NavigationView if navigation is running.
     */
    fun requestStopNavigation(): NavCommandExecutionResult {
        if (!_navigationState.value.isNavigating) {
            return NavCommandExecutionResult(
                success = false,
                code = "INVALID_STATE",
                message = "Cannot stop navigation when no session is active"
            )
        }
        val navView = activeNavigationViewRef?.get()
            ?: return NavCommandExecutionResult(
                success = false,
                code = "INVALID_STATE",
                message = "No active NavigationView attached"
            )

        val executed = executeOnMainThread(navView) { it.cancelActiveNavigation() }
        return if (executed) {
            NavCommandExecutionResult(
                success = true,
                code = "OK",
                message = "Navigation stopped"
            )
        } else {
            NavCommandExecutionResult(
                success = false,
                code = "INVALID_STATE",
                message = "Navigation engine could not be stopped"
            )
        }
    }

    private fun executeOnMainThread(navView: NavigationView, action: (NavigationView) -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return action(navView)
        }
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                result.set(action(navView))
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(1500L, TimeUnit.MILLISECONDS)) {
            Timber.w("Timed out awaiting main thread execution for NavigationView command")
            return false
        }
        return result.get()
    }

    // RouteListener implementation for automatic Valhalla rerouting
    override fun allowRerouteFrom(offRoutePoint: Point?): Boolean {
        // Return false to prevent MapLibre's default Mapbox router from crashing on synthetic options.
        // We handle rerouting directly via Valhalla.
        if (offRoutePoint != null) {
            triggerValhallaReroute(offRoutePoint.latitude(), offRoutePoint.longitude())
        } else {
            val loc = lastKnownLocation
            if (loc != null) {
                triggerValhallaReroute(loc.latitude, loc.longitude)
            }
        }
        return false
    }

    override fun onOffRoute(offRoutePoint: Point?) {
        Timber.d("VisteonNavigationBridge onOffRoute: %s", offRoutePoint)
    }

    override fun onRerouteAlong(directionsRoute: DirectionsRoute?) {
        Timber.d("VisteonNavigationBridge onRerouteAlong")
    }

    override fun onFailedReroute(errorMessage: String?) {
        Timber.e("VisteonNavigationBridge onFailedReroute: %s", errorMessage)
    }

    override fun onArrival() {
        Timber.d("VisteonNavigationBridge onArrival")
        hasArrivedFlag = true
        _navigationState.value = _navigationState.value.copy(
            hasArrived = true,
            timestampMs = System.currentTimeMillis()
        )
    }

    fun triggerSimulatedOffRoute() {
        if (!BuildConfig.DEBUG || !isSimulating || !_navigationState.value.isNavigating) {
            Timber.w(
                "Simulated off-route ignored (debug=%s, isSimulating=%s, isNavigating=%s)",
                BuildConfig.DEBUG,
                isSimulating,
                _navigationState.value.isNavigating
            )
            return
        }
        val loc = lastKnownLocation ?: return
        val navView = activeNavigationViewRef?.get() ?: return

        // Create an offset location ~150 meters away to trigger an off-route condition
        val offsetLat = loc.latitude + 0.0015
        val offsetLon = loc.longitude + 0.0015
        val simulatedOffRouteLocation = loc.copy(
            latitude = offsetLat,
            longitude = offsetLon
        )

        activeSimulator?.triggerOffRouteOverride(simulatedOffRouteLocation)
        navView.simulateOffRoute(simulatedOffRouteLocation)
        // Also trigger the Valhalla reroute pipeline directly to ensure testability
        triggerValhallaReroute(offsetLat, offsetLon)
    }

    private fun triggerValhallaReroute(originLat: Double, originLon: Double) {
        val destLat = currentDestinationLat ?: return
        val destLon = currentDestinationLon ?: return
        val service = routingService ?: return
        val navView = activeNavigationViewRef?.get() ?: return

        val now = System.currentTimeMillis()
        // Rate limit rerouting requests: cooldown of at least 3 seconds
        if (isReroutingInFlight || (now - lastRerouteTimeMs) < 3000L) {
            Timber.d("Valhalla reroute throttled or already in-flight")
            return
        }

        isReroutingInFlight = true
        lastRerouteTimeMs = now
        _navigationState.value = _navigationState.value.copy(
            isRerouting = true,
            timestampMs = now
        )

        val origin = Position(longitude = originLon, latitude = originLat)
        val destination = Position(longitude = destLon, latitude = destLat)

        Timber.i("Triggering Valhalla reroute from ($originLat, $originLon) to ($destLat, $destLon)")

        service.requestRoute(
            origin = origin,
            destination = destination,
            onSuccess = { newRoute ->
                isReroutingInFlight = false
                hasArrivedFlag = false
                val nowDone = System.currentTimeMillis()
                val updatedSnapshot = updateAuthoritativeRoute(newRoute, originLat, originLon, nowDone)
                _navigationState.value = _navigationState.value.copy(
                    sessionId = updatedSnapshot?.sessionId ?: currentSessionId,
                    routeId = updatedSnapshot?.routeId ?: _activeRoute.value?.routeId,
                    routeRevision = updatedSnapshot?.revision ?: currentRouteRevision,
                    routeTotalDistanceMeters = updatedSnapshot?.totalDistanceMeters ?: newRoute.distance,
                    routeTotalDurationSeconds = updatedSnapshot?.totalDurationSeconds ?: newRoute.duration,
                    routeDistanceTraveledMeters = 0.0,
                    routeProgressFraction = 0f,
                    isRerouting = false,
                    hasArrived = false,
                    timestampMs = nowDone
                )
                Timber.i("Valhalla reroute succeeded. Updating active navigation route (rev=%d).", currentRouteRevision)
                activeSimulator?.assignRoute(newRoute)
                navView.post {
                    navView.updateRoute(newRoute)
                }
            },
            onError = { error ->
                isReroutingInFlight = false
                _navigationState.value = _navigationState.value.copy(
                    isRerouting = false,
                    timestampMs = System.currentTimeMillis()
                )
                Timber.e(error, "Valhalla reroute failed. Preserving existing route.")
            }
        )
    }

    override fun onMilestoneEvent(
        routeProgress: RouteProgress,
        instruction: String?,
        milestone: Milestone
    ) {
        if (milestone is BannerInstructionMilestone) {
            val instructions = milestone.bannerInstructions
            if (instructions != null) {
                lastBannerInstructions = instructions
            }
        }
        if (routeUtils.isArrivalEvent(routeProgress, milestone)) {
            hasArrivedFlag = true
            val currentState = _navigationState.value
            _navigationState.value = currentState.copy(
                hasArrived = true,
                instructionText = "You have arrived",
                stepDistanceRemainingMeters = 0.0,
                formattedStepDistance = "0 m",
                routeDistanceRemainingMeters = 0.0,
                formattedRouteDistance = "0 m",
                routeDurationRemainingSeconds = 0.0,
                formattedRouteDuration = "0 min",
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    override fun onProgressChange(location: Location, routeProgress: RouteProgress) {
        if (!_navigationState.value.isNavigating) {
            return
        }
        this.lastKnownLocation = location
        val legProgress = routeProgress.currentLegProgress
        val currentStep = legProgress.currentStep
        val stepDistanceRemaining = legProgress.stepDistanceRemaining

        val activeBanner = routeUtils.findCurrentBannerInstructions(currentStep, stepDistanceRemaining)
            ?: lastBannerInstructions
            ?: currentStep.bannerInstructions?.firstOrNull()

        val primaryBanner = activeBanner?.primary
        val maneuver = currentStep.maneuver

        val maneuverType = primaryBanner?.type ?: maneuver.type
        val maneuverModifier = primaryBanner?.modifier ?: maneuver.modifier
        val maneuverTypeRaw = primaryBanner?.type?.text ?: maneuver.type?.text
        val maneuverModifierRaw = primaryBanner?.modifier?.text ?: maneuver.modifier?.text
        val stepIndex = legProgress.stepIndex
        val legIndex = routeProgress.legIndex
        val maneuverId = "L$legIndex-S$stepIndex:${maneuverTypeRaw ?: "none"}:${maneuverModifierRaw ?: "none"}" +
            (maneuver.exit?.let { ":E$it" } ?: "")

        val instructionText = primaryBanner?.text
            ?: maneuver.instruction
            ?: currentStep.name
            ?: ""
        val upcomingStreetName = currentStep.name ?: primaryBanner?.text ?: ""

        val stepDistMeters = stepDistanceRemaining
        val routeDistMeters = routeProgress.distanceRemaining
        val routeDurationSec = routeProgress.durationRemaining

        val formattedStepDist = distanceFormatter?.formatDistance(stepDistMeters)?.toString()
        val formattedRouteDist = distanceFormatter?.formatDistance(routeDistMeters)?.toString()

        val currentEpoch = System.currentTimeMillis()
        val arrivalEpoch = currentEpoch + (routeDurationSec * 1000).toLong()

        val calendar = Calendar.getInstance().apply { timeInMillis = currentEpoch }
        val is24Hour = appContext?.let { DateFormat.is24HourFormat(it) } ?: false
        val formattedEta = TimeFormatter.formatTime(
            calendar,
            routeDurationSec,
            MapLibreNavigationOptions.TimeFormat.NONE_SPECIFIED,
            is24Hour
        )
        val formattedDuration = formatDuration(routeDurationSec)

        val speedKmh = location.speedMetersPerSeconds?.let { it * 3.6f }

        val roundaboutExit = primaryBanner?.components
            ?.firstOrNull { it.type == BannerComponents.Type.EXIT_NUMBER }
            ?.text?.toIntOrNull()
            ?: maneuver.exit

        val bannerLanes = activeBanner?.sub?.components
            ?.filter { it.type == BannerComponents.Type.LANE }
            ?.mapNotNull { comp ->
                val rawDirs = comp.directions ?: return@mapNotNull null
                val dirs = TurnLaneResolver.normalizeDirections(rawDirs)
                if (dirs.isEmpty()) return@mapNotNull null
                VisteonLaneGuidance(
                    indications = dirs,
                    active = comp.active
                )
            }
            ?.takeIf { it.isNotEmpty() }

        val intersectionLanes = TurnLaneResolver.findRelevantIntersectionLanes(routeProgress)
            .mapNotNull { lane ->
                val dirs = TurnLaneResolver.normalizeDirections(lane.indications ?: emptyList())
                if (dirs.isEmpty()) return@mapNotNull null
                val recommended = TurnLaneResolver.isLaneRecommended(lane)
                VisteonLaneGuidance(
                    indications = dirs,
                    valid = lane.valid,
                    active = lane.active ?: recommended,
                    validIndication = TurnLaneResolver.normalizeIndication(lane.validIndication)
                )
            }
            .takeIf { it.isNotEmpty() }

        val resolvedLanes = bannerLanes ?: intersectionLanes
        val mutedNow = runCatching { activeNavigationViewRef?.get()?.isVoiceMuted() }.getOrNull()
        val routeSnapshot = updateAuthoritativeRoute(
            route = routeProgress.directionsRoute,
            originLatFallback = location.latitude,
            originLonFallback = location.longitude,
            nowMs = currentEpoch
        )
        val totalRouteDist = routeSnapshot?.totalDistanceMeters ?: routeProgress.directionsRoute.distance
        val totalRouteDur = routeSnapshot?.totalDurationSeconds ?: routeProgress.directionsRoute.duration
        val traveledMeters = routeProgress.distanceTraveled.coerceAtLeast(0.0)
        val progressFrac = routeProgress.fractionTraveled.coerceIn(0f, 1f)
        val (resolvedSpeedLimitKmh, resolvedSpeedLimitSource, resolvedSpeedLimitValid) =
            resolveSpeedLimit(routeProgress, isSimulating, activeSimulator?.simState?.value?.simulatedSpeedLimitKmh)

        VisteonLocationTracker.updateNavigationContext(
            isNavigating = true,
            isSimulated = isSimulating,
            sessionId = routeSnapshot?.sessionId ?: currentSessionId,
            routeId = routeSnapshot?.routeId,
            routeRevision = routeSnapshot?.revision ?: currentRouteRevision,
            routeTotalDistanceMeters = totalRouteDist,
            routeDistanceTraveledMeters = traveledMeters,
            routeDistanceRemainingMeters = routeDistMeters,
            routeProgressFraction = progressFrac,
            speedLimitKmh = resolvedSpeedLimitKmh,
            speedLimitSource = resolvedSpeedLimitSource,
            isSpeedLimitValid = resolvedSpeedLimitValid
        )
        if (!isSimulating) {
            VisteonLocationTracker.onNavigationLocationTick(
                location = location,
                isSimulated = false
            )
        }

        _navigationState.value = VisteonNavigationState(
            isNavigating = true,
            isSimulated = isSimulating,
            sessionId = routeSnapshot?.sessionId ?: currentSessionId,
            routeId = routeSnapshot?.routeId,
            routeRevision = routeSnapshot?.revision ?: currentRouteRevision,
            maneuverId = maneuverId,
            maneuverType = maneuverType,
            maneuverModifier = maneuverModifier,
            maneuverTypeRaw = maneuverTypeRaw,
            maneuverModifierRaw = maneuverModifierRaw,
            instructionText = instructionText,
            upcomingStreetName = upcomingStreetName,
            roundaboutExitNumber = roundaboutExit,
            laneGuidance = resolvedLanes,
            isRerouting = isReroutingInFlight,
            hasArrived = hasArrivedFlag,
            isVoiceMuted = mutedNow,
            stepDistanceRemainingMeters = stepDistMeters,
            formattedStepDistance = formattedStepDist,
            routeTotalDistanceMeters = totalRouteDist,
            routeTotalDurationSeconds = totalRouteDur,
            routeDistanceTraveledMeters = traveledMeters,
            routeProgressFraction = progressFrac,
            routeDistanceRemainingMeters = routeDistMeters,
            formattedRouteDistance = formattedRouteDist,
            routeDurationRemainingSeconds = routeDurationSec,
            formattedRouteDuration = formattedDuration,
            estimatedArrivalTimestampMs = arrivalEpoch,
            formattedEstimatedArrivalTime = formattedEta,
            currentLatitude = location.latitude,
            currentLongitude = location.longitude,
            currentBearing = location.bearing,
            currentSpeedKmh = speedKmh,
            speedLimitKmh = resolvedSpeedLimitKmh,
            speedLimitSource = resolvedSpeedLimitSource,
            isSpeedLimitValid = resolvedSpeedLimitValid,
            originLatitude = routeSnapshot?.originLatitude ?: currentOriginLat,
            originLongitude = routeSnapshot?.originLongitude ?: currentOriginLon,
            destinationName = currentDestinationName,
            destinationLatitude = currentDestinationLat,
            destinationLongitude = currentDestinationLon,
            timestampMs = currentEpoch
        )
    }

    internal fun resolveSpeedLimit(
        routeProgress: RouteProgress,
        isSimulated: Boolean,
        simulatedLimitKmh: Float?
    ): Triple<Float?, SpeedLimitSource, Boolean> {
        return resolveSpeedLimitFromMaxSpeed(
            maxSpeed = routeProgress.currentLegAnnotation?.maxSpeed,
            isSimulated = isSimulated,
            simulatedLimitKmh = simulatedLimitKmh
        )
    }

    internal fun resolveSpeedLimitFromMaxSpeed(
        maxSpeed: org.maplibre.navigation.core.models.MaxSpeed?,
        isSimulated: Boolean,
        simulatedLimitKmh: Float?
    ): Triple<Float?, SpeedLimitSource, Boolean> {
        if (isSimulated) {
            val cleanSim = simulatedLimitKmh?.takeIf { it.isFinite() && it > 0f }
            return if (cleanSim != null) {
                Triple(cleanSim, SpeedLimitSource.SIMULATED, true)
            } else {
                Triple(null, SpeedLimitSource.UNKNOWN, false)
            }
        }
        if (maxSpeed == null || maxSpeed.unknown == true || maxSpeed.none == true) {
            return Triple(null, SpeedLimitSource.UNKNOWN, false)
        }
        val rawSpeed = maxSpeed.speed ?: return Triple(null, SpeedLimitSource.UNKNOWN, false)
        if (rawSpeed <= 0) return Triple(null, SpeedLimitSource.UNKNOWN, false)
        val kmh = when (maxSpeed.unit) {
            SpeedLimit.Unit.MPH -> rawSpeed * 1.60934f
            SpeedLimit.Unit.KMPH, null -> rawSpeed.toFloat()
        }
        return Triple(kmh, SpeedLimitSource.ROUTE_ANNOTATION, true)
    }

    private fun formatDuration(seconds: Double): String {
        val totalMinutes = Math.round(seconds / 60.0)
        return if (totalMinutes < 60) {
            "$totalMinutes min"
        } else {
            val hours = totalMinutes / 60
            val minutes = totalMinutes % 60
            "${hours}h ${minutes}m"
        }
    }
}

