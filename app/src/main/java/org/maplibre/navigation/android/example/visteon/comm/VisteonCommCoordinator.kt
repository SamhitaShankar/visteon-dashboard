package org.maplibre.navigation.android.example.visteon.comm

import android.bluetooth.BluetoothAdapter
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.visteon.ble.AuthorizedDeviceStore
import org.maplibre.navigation.android.example.visteon.ble.BleAvailabilityPayload
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkChunkPayload
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkEndPayload
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkMetaPayload
import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleCommandResultPayload
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
import org.maplibre.navigation.android.example.visteon.ble.BleDeviceInfoEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleDeviceInfoPayload
import org.maplibre.navigation.android.example.visteon.ble.BleDualMtuVerificationReport
import org.maplibre.navigation.android.example.visteon.ble.BleMediaEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleMessageType
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationEventEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleNotificationStateEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BlePacketFramer
import org.maplibre.navigation.android.example.visteon.ble.BlePacketReassembler
import org.maplibre.navigation.android.example.visteon.ble.BlePermissionHelper
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolVerificationRunner
import org.maplibre.navigation.android.example.visteon.ble.BleRouteChunkPayload
import org.maplibre.navigation.android.example.visteon.ble.BleRouteClearPayload
import org.maplibre.navigation.android.example.visteon.ble.BleRouteEndPayload
import org.maplibre.navigation.android.example.visteon.ble.BleRouteMetaEnvelope
import org.maplibre.navigation.android.example.visteon.ble.BleRouteMetaPayload
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.BleVehicleTelemetryEnvelope
import org.maplibre.navigation.android.example.visteon.ble.MediaCommandHandler
import org.maplibre.navigation.android.example.visteon.ble.NavigationCommandHandler
import org.maplibre.navigation.android.example.visteon.ble.SharedPreferencesAuthorizedDeviceStore
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleManager
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleUiState
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.location.RawLocationSample
import org.maplibre.navigation.android.example.visteon.location.VehicleLocationSource
import org.maplibre.navigation.android.example.visteon.location.VehicleTelemetryState
import org.maplibre.navigation.android.example.visteon.location.VehicleTelemetryStatus
import org.maplibre.navigation.android.example.visteon.location.VehicleTrackingMode
import org.maplibre.navigation.android.example.visteon.location.VisteonLocationTracker
import org.maplibre.navigation.android.example.visteon.classic.BluetoothClassicManager
import org.maplibre.navigation.android.example.visteon.classic.BluetoothClassicUiState
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameCodec
import org.maplibre.navigation.android.example.visteon.classic.RfcommFrameDecoder
import org.maplibre.navigation.android.example.visteon.classic.RfcommProtocolVerificationRunner
import org.maplibre.navigation.android.example.visteon.classic.RfcommVerificationReport
import org.maplibre.navigation.android.example.visteon.classic.VisteonClassicConstants
import org.maplibre.navigation.android.example.visteon.media.ArtworkTransferProgress
import org.maplibre.navigation.android.example.visteon.media.ArtworkTransferReassembler
import org.maplibre.navigation.android.example.visteon.media.ArtworkTransferState
import org.maplibre.navigation.android.example.visteon.media.MediaCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.media.PreparedArtwork
import org.maplibre.navigation.android.example.visteon.media.VisteonArtworkProcessor
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaManager
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.android.example.visteon.notifications.NotificationEventType
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPriority
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPrivacyFilter
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPrivacyMode
import org.maplibre.navigation.android.example.visteon.notifications.SupportedAppCategory
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationEvent
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationPreferences
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationState
import org.maplibre.navigation.android.example.visteon.route.PreparedRouteSnapshot
import org.maplibre.navigation.android.example.visteon.route.RouteTransferProgress
import org.maplibre.navigation.android.example.visteon.route.RouteTransferReassembler
import org.maplibre.navigation.android.example.visteon.route.RouteTransferState
import org.maplibre.navigation.android.example.visteon.route.VisteonRouteProcessor
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences
import org.maplibre.navigation.core.models.DirectionsRoute
import org.maplibre.navigation.core.models.RouteLeg
import org.maplibre.navigation.core.models.UnitType
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

enum class UserBluetoothStatus {
    UNAVAILABLE,
    PERMISSIONS_REQUIRED,
    BLUETOOTH_OFF,
    CONNECTED,
    CONNECTING,
    DISCONNECTED
}

data class UserConnectionSummary(
    val status: UserBluetoothStatus,
    val statusText: String,
    val detailText: String
)

enum class ConnectionCardMode {
    EMPTY,
    CONNECTED,
    CONNECTING,
    RECONNECTING,
    FAILED
}

data class ConnectionDashboardCardState(
    val mode: ConnectionCardMode,
    val title: String,
    val subtitle: String,
    val showDisconnectButton: Boolean,
    val disconnectButtonLabel: String,
    val showSecondaryAction: Boolean,
    val secondaryActionLabel: String,
    val targetAddress: String?,
    val targetName: String?
)

data class ConnectionDeviceListItem(
    val address: String,
    val name: String,
    val subtitle: String,
    val isPaired: Boolean,
    val isDiscovered: Boolean,
    val isDashboardCompatible: Boolean,
    val isAuthorized: Boolean,
    val isConnected: Boolean,
    val isConnecting: Boolean
)

data class IntegrationVerificationReport(
    val capabilitiesPassed: Boolean,
    val navigationPassed: Boolean,
    val vehicleTelemetryPassed: Boolean,
    val routeGeometryPassed: Boolean,
    val mediaAndArtworkPassed: Boolean,
    val notificationsPassed: Boolean,
    val commandsPassed: Boolean,
    val rfcommFramingPassed: Boolean,
    val bleMtu23Passed: Boolean,
    val bleMtu247Passed: Boolean
) {
    val overallPassed: Boolean
        get() = capabilitiesPassed &&
            navigationPassed &&
            vehicleTelemetryPassed &&
            routeGeometryPassed &&
            mediaAndArtworkPassed &&
            notificationsPassed &&
            commandsPassed &&
            rfcommFramingPassed &&
            bleMtu23Passed &&
            bleMtu247Passed
}

data class VisteonCommUiState(
    val selectedTransport: VisteonTransportType = VisteonTransportType.BLE_GATT,
    val isBluetoothAdapterAvailable: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val hasPermissions: Boolean = false,
    val authorizedAddresses: Set<String> = emptySet(),
    val liveTelemetryInspectionEnabled: Boolean = BuildConfig.DEBUG,
    val latestOutgoingTelemetryJson: String? = null,
    val latestOutgoingPayloadBytes: Int = 0,
    val latestOutgoingBlePackets: Int = 0,
    val latestOutgoingRouteJson: String? = null,
    val routeTransferProgress: RouteTransferProgress = RouteTransferProgress(),
    val routeLoopbackSummary: String? = null,
    val vehicleTelemetry: VehicleTelemetryState = VehicleTelemetryState(),
    val dashboardTrackingEnabled: Boolean = true,
    val latestOutgoingVehicleJson: String? = null,
    val vehicleLoopbackSummary: String? = null,
    val latestOutgoingMediaJson: String? = null,
    val mediaState: VisteonMediaState = VisteonMediaState(),
    val artworkTransferProgress: ArtworkTransferProgress = ArtworkTransferProgress(),
    val mediaLoopbackSummary: String? = null,
    val notificationState: VisteonNotificationState = VisteonNotificationState(),
    val latestOutgoingNotificationJson: String? = null,
    val notificationLoopbackSummary: String? = null,
    val latestDeviceInfoJson: String? = null,
    val integrationVerificationSummary: String? = null,
    val classicState: BluetoothClassicUiState = BluetoothClassicUiState(),
    val bleState: VisteonBleUiState = VisteonBleUiState(),
    val commandLogs: List<String> = emptyList(),
    val diagnosticLogs: List<String> = emptyList()
)

/**
 * Unified Dashboard communication coordinator managing:
 * - Single active physical transport (Bluetooth Classic RFCOMM primary, BLE GATT alternative).
 * - Single subscription to [VisteonNavigationBridge.navigationState] and [VisteonMediaManager.mediaState].
 * - Single extensible [BleCommandDispatcher] supporting navigation and media controls.
 * - Coalesced nav/media telemetry + paced low-priority chunked artwork transfers.
 */
object VisteonCommCoordinator : VisteonTransportCallbacks {

    private val _uiState = MutableStateFlow(VisteonCommUiState())
    val uiState: StateFlow<VisteonCommUiState> = _uiState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val initialized = AtomicBoolean(false)
    private val nextMessageId = AtomicInteger(1)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var appContext: Context? = null

    private var authorizedStore: AuthorizedDeviceStore? = null
    private var navSubJob: Job? = null
    private var routeSubJob: Job? = null
    private var vehicleSubJob: Job? = null
    private var mediaSubJob: Job? = null
    private var notifSubJob: Job? = null
    private var bleSubJob: Job? = null
    private var classicSubJob: Job? = null
    private var coalesceJob: Job? = null
    private var vehicleCoalesceJob: Job? = null
    private var mediaCoalesceJob: Job? = null
    private var artworkTransferJob: Job? = null
    private var routeTransferJob: Job? = null

    @Volatile
    private var lastSentSignature: String? = null

    @Volatile
    private var lastSentTransitionKey: String? = null

    @Volatile
    private var lastSentTimeMs: Long = 0L

    @Volatile
    private var pendingState: VisteonNavigationState? = null

    @Volatile
    private var lastSentMediaSignature: String? = null

    @Volatile
    private var lastMediaSentTimeMs: Long = 0L

    @Volatile
    private var pendingMediaState: VisteonMediaState? = null

    @Volatile
    private var lastTransferredArtworkId: String? = null

    @Volatile
    private var activeArtworkTransferId: String? = null

    @Volatile
    private var lastTransferredRouteKey: String? = null

    @Volatile
    private var activeRouteTransferKey: String? = null

    @Volatile
    private var activeRouteSnapshotForCancel: PreparedRouteSnapshot? = null

    @Volatile
    private var hadActiveRouteOnTransport: Boolean = false

    @Volatile
    private var lastSentVehicleSignature: String? = null

    @Volatile
    private var lastVehicleSentTimeMs: Long = 0L

    @Volatile
    private var pendingVehicleState: VehicleTelemetryState? = null

    @Volatile
    private var lastSentNotifEventKey: String? = null

    @Volatile
    private var lastSentNotifStateKey: String? = null

    private val navHandler = object : NavigationCommandHandler {
        override fun currentNavigationState(): VisteonNavigationState {
            return VisteonNavigationBridge.navigationState.value
        }

        override fun onGetNavRequested(state: VisteonNavigationState) {
            activePhysicalTransport()?.takeIf { it.isReady }?.let { transport ->
                pushTelemetryToTransport(transport, state, forceSend = true)
            }
        }

        override fun onGetRouteRequested(): Boolean {
            val transport = activePhysicalTransport()?.takeIf { it.isReady } ?: return false
            val currentRoute = VisteonNavigationBridge.activeRoute.value ?: run {
                pushRouteClearToTransport(transport, sessionId = null, reason = "GET_ROUTE_IDLE")
                return false
            }
            startRouteTransfer(transport, currentRoute, forceRestart = true)
            return true
        }

        override fun onGetVehicleRequested(): Boolean {
            val transport = activePhysicalTransport()?.takeIf { it.isReady } ?: return false
            pushVehicleStateToTransport(transport, VisteonLocationTracker.telemetryState.value, forceSend = true)
            return true
        }

        override fun onGetCapabilitiesRequested(): BleDeviceInfoPayload {
            val caps = buildCurrentCapabilitiesPayload()
            activePhysicalTransport()?.takeIf { it.isReady }?.let { transport ->
                pushDeviceInfoToTransport(transport, caps)
            }
            return caps
        }

        override fun onGetSyncRequested(): Boolean {
            val transport = activePhysicalTransport()?.takeIf { it.isReady } ?: return false
            performFullStateSync(transport, reason = "GET_SYNC")
            return true
        }

        override fun setMuted(muted: Boolean): NavCommandExecutionResult {
            return VisteonNavigationBridge.requestMuteChange(muted)
        }

        override fun stopNavigation(): NavCommandExecutionResult {
            return VisteonNavigationBridge.requestStopNavigation()
        }
    }

    private val mediaHandler = object : MediaCommandHandler {
        override fun currentMediaState(): VisteonMediaState {
            return VisteonMediaManager.mediaState.value
        }

        override fun onGetMediaStateRequested(state: VisteonMediaState) {
            activePhysicalTransport()?.takeIf { it.isReady }?.let { transport ->
                pushMediaToTransport(transport, state, forceSend = true)
                state.artworkId?.let { artId ->
                    if (artId != lastTransferredArtworkId) {
                        VisteonMediaManager.getPreparedArtwork(artId)?.let { prepared ->
                            startArtworkTransfer(transport, prepared)
                        }
                    }
                }
            }
        }

        override fun play(): MediaCommandExecutionResult = VisteonMediaManager.play()
        override fun pause(): MediaCommandExecutionResult = VisteonMediaManager.pause()
        override fun next(): MediaCommandExecutionResult = VisteonMediaManager.next()
        override fun previous(): MediaCommandExecutionResult = VisteonMediaManager.previous()
        override fun seekTo(positionMs: Long): MediaCommandExecutionResult = VisteonMediaManager.seekTo(positionMs)
        override fun volumeUp(): MediaCommandExecutionResult = VisteonMediaManager.volumeUp()
        override fun volumeDown(): MediaCommandExecutionResult = VisteonMediaManager.volumeDown()
        override fun setVolume(volume: Int): MediaCommandExecutionResult = VisteonMediaManager.setVolume(volume)
    }

    private val commandDispatcher = BleCommandDispatcher(navHandler, mediaHandler)

    fun init(context: Context) {
        val app = context.applicationContext
        this.appContext = app
        if (authorizedStore == null) {
            authorizedStore = SharedPreferencesAuthorizedDeviceStore(app)
        }

        VisteonMediaManager.init(app)
        VisteonNotificationManager.init(app)
        VisteonLocationTracker.init(app)
        BluetoothClassicManager.init(app, this)
        VisteonBleManager.initWithCoordinator(app, this)
        refreshEnvironmentStatus()

        if (initialized.compareAndSet(false, true)) {
            observeTransports()
            observeNavigationTelemetry()
            observeRouteLifecycle()
            observeVehicleTelemetry()
            observeMediaTelemetry()
            observeNotificationTelemetry()
            appendDiagnosticLog("SYSTEM", "VisteonCommCoordinator initialized (Classic RFCOMM primary + Route, Vehicle, Media & Notifications ready)")
        }
    }

    fun selectTransport(transport: VisteonTransportType) {
        val current = _uiState.value.selectedTransport
        if (current == transport) return

        cancelActiveArtworkTransfer(sendCancelFrame = false)
        cancelActiveRouteTransfer(sendTerminalStatus = null)
        when (current) {
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM -> BluetoothClassicManager.disconnect(manual = true)
            VisteonTransportType.BLE_GATT -> VisteonBleManager.disconnect(manual = true)
        }

        coalesceJob?.cancel()
        vehicleCoalesceJob?.cancel()
        mediaCoalesceJob?.cancel()
        pendingState = null
        pendingVehicleState = null
        pendingMediaState = null
        lastSentSignature = null
        lastSentTransitionKey = null
        lastSentVehicleSignature = null
        lastSentMediaSignature = null
        lastTransferredArtworkId = null
        lastTransferredRouteKey = null
        hadActiveRouteOnTransport = false
        VisteonLocationTracker.setDashboardTrackingAuthorization(
            authorized = false,
            enabledByUser = _uiState.value.dashboardTrackingEnabled
        )
        lastSentNotifEventKey = null
        lastSentNotifStateKey = null
        commandDispatcher.resetSession()

        _uiState.value = _uiState.value.copy(selectedTransport = transport)
        if (_uiState.value.liveTelemetryInspectionEnabled) {
            updateLocalTelemetryPreview(VisteonNavigationBridge.navigationState.value)
            updateLocalMediaPreview(VisteonMediaManager.mediaState.value)
            updateLocalNotificationPreview(VisteonNotificationManager.state.value)
        }
        appendDiagnosticLog("TRANSPORT", "Switched active transport -> ${transport.displayName}")
    }

    fun refreshEnvironmentStatus() {
        val ctx = appContext ?: return
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
        val hasPerms = BlePermissionHelper.hasAllCoreBlePermissions(ctx)
        val enabled = BlePermissionHelper.isBluetoothEnabled(ctx)
        val auth = authorizedStore?.getAuthorizedAddresses() ?: emptySet()

        BluetoothClassicManager.refreshEnvironmentStatus()
        VisteonBleManager.refreshEnvironmentStatus()
        VisteonMediaManager.refreshActiveSessions()
        VisteonNotificationManager.onAccessOrEnvironmentChanged()
        VisteonLocationTracker.refreshEnvironmentAndSubscription()

        _uiState.value = _uiState.value.copy(
            isBluetoothAdapterAvailable = adapter != null,
            isBluetoothEnabled = enabled,
            hasPermissions = hasPerms,
            authorizedAddresses = auth
        )
    }

    fun onBluetoothAdapterStateChanged(state: Int) {
        BluetoothClassicManager.onBluetoothAdapterStateChanged(state)
        VisteonBleManager.onBluetoothAdapterStateChanged(state)
        if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
            cancelActiveArtworkTransfer(sendCancelFrame = false)
            coalesceJob?.cancel()
            mediaCoalesceJob?.cancel()
            pendingState = null
            pendingMediaState = null
            lastSentSignature = null
            lastSentMediaSignature = null
            lastTransferredArtworkId = null
        }
        refreshEnvironmentStatus()
        when (state) {
            BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                _uiState.value = _uiState.value.copy(isBluetoothEnabled = false)
            }
            BluetoothAdapter.STATE_ON -> {
                if (_uiState.value.isBluetoothAdapterAvailable) {
                    _uiState.value = _uiState.value.copy(isBluetoothEnabled = true)
                }
            }
        }
    }

    /**
     * Resolves consistent, user-friendly Bluetooth connection status without internal protocol jargon.
     */
    fun resolveUserConnectionSummary(ui: VisteonCommUiState): UserConnectionSummary {
        if (!ui.isBluetoothAdapterAvailable) {
            return UserConnectionSummary(
                status = UserBluetoothStatus.UNAVAILABLE,
                statusText = "Bluetooth Unavailable",
                detailText = "Bluetooth hardware unavailable"
            )
        }
        if (!ui.hasPermissions) {
            return UserConnectionSummary(
                status = UserBluetoothStatus.PERMISSIONS_REQUIRED,
                statusText = "Permissions Needed",
                detailText = "Tap to grant permissions"
            )
        }
        if (!ui.isBluetoothEnabled) {
            return UserConnectionSummary(
                status = UserBluetoothStatus.BLUETOOTH_OFF,
                statusText = "Bluetooth Off",
                detailText = "Turn on Bluetooth to connect"
            )
        }

        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM &&
            ui.bleState.connectionState != BleConnectionState.READY &&
            ui.bleState.connectionState != BleConnectionState.CONNECTING &&
            ui.bleState.connectionState != BleConnectionState.DISCOVERING &&
            ui.bleState.connectionState != BleConnectionState.RECONNECTING
        return if (isClassic) {
            val cs = ui.classicState
            when (cs.connectionState) {
                DashboardConnectionState.READY -> UserConnectionSummary(
                    status = UserBluetoothStatus.CONNECTED,
                    statusText = "Connected",
                    detailText = cs.selectedDeviceName ?: cs.selectedDeviceAddress ?: "Visteon Device"
                )
                DashboardConnectionState.CONNECTING,
                DashboardConnectionState.PAIRING,
                DashboardConnectionState.RECONNECTING -> UserConnectionSummary(
                    status = UserBluetoothStatus.CONNECTING,
                    statusText = "Connecting...",
                    detailText = cs.selectedDeviceName ?: "Connecting to dashboard"
                )
                else -> UserConnectionSummary(
                    status = UserBluetoothStatus.DISCONNECTED,
                    statusText = "Disconnected",
                    detailText = "Tap to scan & connect"
                )
            }
        } else {
            val bs = ui.bleState
            when (bs.connectionState) {
                BleConnectionState.READY -> UserConnectionSummary(
                    status = UserBluetoothStatus.CONNECTED,
                    statusText = "Connected",
                    detailText = bs.connectedDeviceName ?: bs.connectedDeviceAddress ?: "Visteon Device"
                )
                BleConnectionState.CONNECTING,
                BleConnectionState.DISCOVERING,
                BleConnectionState.RECONNECTING -> UserConnectionSummary(
                    status = UserBluetoothStatus.CONNECTING,
                    statusText = "Connecting...",
                    detailText = bs.connectedDeviceName ?: "Connecting to dashboard"
                )
                else -> UserConnectionSummary(
                    status = UserBluetoothStatus.DISCONNECTED,
                    statusText = "Disconnected",
                    detailText = "Tap to scan & connect"
                )
            }
        }
    }

    /**
     * Authoritative presentation state for the Connected Dashboard card on [VisteonConnectionActivity].
     * Ensures stale device names and Disconnect actions never appear when disconnected or failed.
     */
    fun resolveConnectionCardState(ui: VisteonCommUiState): ConnectionDashboardCardState {
        if (!ui.isBluetoothAdapterAvailable) {
            return ConnectionDashboardCardState(
                mode = ConnectionCardMode.EMPTY,
                title = "No dashboard connected",
                subtitle = "Bluetooth hardware unavailable",
                showDisconnectButton = false,
                disconnectButtonLabel = "Disconnect",
                showSecondaryAction = false,
                secondaryActionLabel = "Retry",
                targetAddress = null,
                targetName = null
            )
        }
        if (!ui.hasPermissions) {
            return ConnectionDashboardCardState(
                mode = ConnectionCardMode.EMPTY,
                title = "No dashboard connected",
                subtitle = "Grant Bluetooth permissions to connect",
                showDisconnectButton = false,
                disconnectButtonLabel = "Disconnect",
                showSecondaryAction = false,
                secondaryActionLabel = "Retry",
                targetAddress = null,
                targetName = null
            )
        }
        if (!ui.isBluetoothEnabled) {
            return ConnectionDashboardCardState(
                mode = ConnectionCardMode.EMPTY,
                title = "No dashboard connected",
                subtitle = "Turn on Bluetooth to connect",
                showDisconnectButton = false,
                disconnectButtonLabel = "Disconnect",
                showSecondaryAction = false,
                secondaryActionLabel = "Retry",
                targetAddress = null,
                targetName = null
            )
        }

        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM &&
            ui.bleState.connectionState != BleConnectionState.READY &&
            ui.bleState.connectionState != BleConnectionState.CONNECTING &&
            ui.bleState.connectionState != BleConnectionState.DISCOVERING &&
            ui.bleState.connectionState != BleConnectionState.RECONNECTING
        return if (isClassic) {
            val cs = ui.classicState
            val addr = cs.selectedDeviceAddress
            val name = cs.selectedDeviceName ?: addr
            when (cs.connectionState) {
                DashboardConnectionState.READY -> ConnectionDashboardCardState(
                    mode = ConnectionCardMode.CONNECTED,
                    title = name ?: "Visteon Dashboard",
                    subtitle = "Connected",
                    showDisconnectButton = true,
                    disconnectButtonLabel = "Disconnect",
                    showSecondaryAction = true,
                    secondaryActionLabel = "Forget",
                    targetAddress = addr,
                    targetName = name
                )
                DashboardConnectionState.CONNECTING,
                DashboardConnectionState.PAIRING -> ConnectionDashboardCardState(
                    mode = ConnectionCardMode.CONNECTING,
                    title = name ?: "Dashboard",
                    subtitle = if (cs.connectionState == DashboardConnectionState.PAIRING) "Pairing..." else "Connecting...",
                    showDisconnectButton = true,
                    disconnectButtonLabel = "Cancel",
                    showSecondaryAction = false,
                    secondaryActionLabel = "Forget",
                    targetAddress = addr,
                    targetName = name
                )
                DashboardConnectionState.RECONNECTING -> ConnectionDashboardCardState(
                    mode = ConnectionCardMode.RECONNECTING,
                    title = name ?: "Dashboard",
                    subtitle = "Reconnecting...",
                    showDisconnectButton = true,
                    disconnectButtonLabel = "Cancel",
                    showSecondaryAction = false,
                    secondaryActionLabel = "Forget",
                    targetAddress = addr,
                    targetName = name
                )
                else -> {
                    val errMsg = cs.lastErrorMessage
                    val retryAddr = cs.lastAttemptedAddress
                    val retryName = cs.lastAttemptedName
                    if (!errMsg.isNullOrBlank() && retryAddr != null) {
                        ConnectionDashboardCardState(
                            mode = ConnectionCardMode.FAILED,
                            title = "No dashboard connected",
                            subtitle = errMsg,
                            showDisconnectButton = false,
                            disconnectButtonLabel = "Disconnect",
                            showSecondaryAction = true,
                            secondaryActionLabel = "Retry",
                            targetAddress = retryAddr,
                            targetName = retryName
                        )
                    } else {
                        ConnectionDashboardCardState(
                            mode = ConnectionCardMode.EMPTY,
                            title = "No dashboard connected",
                            subtitle = "Select a paired or discovered device below",
                            showDisconnectButton = false,
                            disconnectButtonLabel = "Disconnect",
                            showSecondaryAction = false,
                            secondaryActionLabel = "Retry",
                            targetAddress = null,
                            targetName = null
                        )
                    }
                }
            }
        } else {
            val bs = ui.bleState
            val addr = bs.connectedDeviceAddress
            val name = bs.connectedDeviceName ?: addr
            when (bs.connectionState) {
                BleConnectionState.READY -> ConnectionDashboardCardState(
                    mode = ConnectionCardMode.CONNECTED,
                    title = name ?: "Visteon Dashboard",
                    subtitle = "Connected",
                    showDisconnectButton = true,
                    disconnectButtonLabel = "Disconnect",
                    showSecondaryAction = true,
                    secondaryActionLabel = "Forget",
                    targetAddress = addr,
                    targetName = name
                )
                BleConnectionState.CONNECTING,
                BleConnectionState.DISCOVERING -> ConnectionDashboardCardState(
                    mode = ConnectionCardMode.CONNECTING,
                    title = name ?: "Dashboard",
                    subtitle = "Connecting...",
                    showDisconnectButton = true,
                    disconnectButtonLabel = "Cancel",
                    showSecondaryAction = false,
                    secondaryActionLabel = "Forget",
                    targetAddress = addr,
                    targetName = name
                )
                BleConnectionState.RECONNECTING -> ConnectionDashboardCardState(
                    mode = ConnectionCardMode.RECONNECTING,
                    title = name ?: "Dashboard",
                    subtitle = "Reconnecting...",
                    showDisconnectButton = true,
                    disconnectButtonLabel = "Cancel",
                    showSecondaryAction = false,
                    secondaryActionLabel = "Forget",
                    targetAddress = addr,
                    targetName = name
                )
                else -> {
                    val errMsg = bs.lastErrorMessage
                    val retryAddr = bs.lastAttemptedAddress
                    val retryName = bs.lastAttemptedName
                    if (!errMsg.isNullOrBlank() && retryAddr != null) {
                        ConnectionDashboardCardState(
                            mode = ConnectionCardMode.FAILED,
                            title = "No dashboard connected",
                            subtitle = errMsg,
                            showDisconnectButton = false,
                            disconnectButtonLabel = "Disconnect",
                            showSecondaryAction = true,
                            secondaryActionLabel = "Retry",
                            targetAddress = retryAddr,
                            targetName = retryName
                        )
                    } else {
                        ConnectionDashboardCardState(
                            mode = ConnectionCardMode.EMPTY,
                            title = "No dashboard connected",
                            subtitle = "Select a paired or discovered device below",
                            showDisconnectButton = false,
                            disconnectButtonLabel = "Disconnect",
                            showSecondaryAction = false,
                            secondaryActionLabel = "Retry",
                            targetAddress = null,
                            targetName = null
                        )
                    }
                }
            }
        }
    }

    /**
     * Merges paired and discovered devices for the active transport without duplicates,
     * preserving evidence-based dashboard compatibility and clean status labels.
     */
    fun buildConnectionDeviceList(ui: VisteonCommUiState): List<ConnectionDeviceListItem> {
        if (!ui.isBluetoothAdapterAvailable || !ui.hasPermissions || !ui.isBluetoothEnabled) {
            return emptyList()
        }

        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM &&
            ui.bleState.connectionState != BleConnectionState.READY &&
            ui.bleState.connectionState != BleConnectionState.CONNECTING &&
            ui.bleState.connectionState != BleConnectionState.DISCOVERING &&
            ui.bleState.connectionState != BleConnectionState.RECONNECTING
        return if (isClassic) {
            val cs = ui.classicState
            val pairedMap = cs.pairedDevices.associateBy { it.address.uppercase() }
            val discoveredMap = cs.discoveredDevices.associateBy { it.address.uppercase() }
            val activeAddr = cs.selectedDeviceAddress?.uppercase()
            val isReady = cs.connectionState == DashboardConnectionState.READY
            val isConnectingState = cs.connectionState == DashboardConnectionState.CONNECTING ||
                cs.connectionState == DashboardConnectionState.PAIRING ||
                cs.connectionState == DashboardConnectionState.RECONNECTING

            (pairedMap.keys + discoveredMap.keys).distinct().map { addr ->
                val p = pairedMap[addr]
                val d = discoveredMap[addr]
                val isPaired = p != null || d?.isBonded == true
                val isDiscovered = d != null
                val isAuthorized = p?.isAuthorized == true || d?.isAuthorized == true
                val displayName = listOfNotNull(p?.name, d?.name)
                    .firstOrNull { it.isNotBlank() && !it.equals(addr, ignoreCase = true) }
                    ?: p?.name?.takeIf { it.isNotBlank() }
                    ?: d?.name?.takeIf { it.isNotBlank() }
                    ?: addr
                val connected = isReady && activeAddr == addr
                val connecting = isConnectingState && activeAddr == addr
                val compatible = connected

                val metaParts = buildList {
                    if (connected) add("Connected")
                    else if (connecting) add(
                        if (cs.connectionState == DashboardConnectionState.RECONNECTING) "Reconnecting..." else "Connecting..."
                    )
                    if (compatible) add("Visteon Dashboard")
                    add(if (isPaired) "Paired" else "Available")
                    if (isAuthorized && !connected) add("Remembered")
                    d?.rssi?.let { add("$it dBm") }
                    add(addr)
                }

                ConnectionDeviceListItem(
                    address = addr,
                    name = displayName,
                    subtitle = metaParts.joinToString(" • "),
                    isPaired = isPaired,
                    isDiscovered = isDiscovered,
                    isDashboardCompatible = compatible,
                    isAuthorized = isAuthorized,
                    isConnected = connected,
                    isConnecting = connecting
                )
            }.sortedWith(
                compareByDescending<ConnectionDeviceListItem> { it.isConnected }
                    .thenByDescending { it.isConnecting }
                    .thenByDescending { it.isDashboardCompatible }
                    .thenByDescending { it.isPaired }
                    .thenByDescending { it.isAuthorized }
                    .thenBy { it.name.lowercase(Locale.US) }
            )
        } else {
            val bs = ui.bleState
            val bondedMap = bs.bondedDevices.associateBy { it.address.uppercase() }
            val scanMap = bs.scanResults.associateBy { it.address.uppercase() }
            val activeAddr = bs.connectedDeviceAddress?.uppercase()
            val isReady = bs.connectionState == BleConnectionState.READY
            val isConnectingState = bs.connectionState == BleConnectionState.CONNECTING ||
                bs.connectionState == BleConnectionState.DISCOVERING ||
                bs.connectionState == BleConnectionState.RECONNECTING

            (bondedMap.keys + scanMap.keys).distinct().map { addr ->
                val b = bondedMap[addr]
                val s = scanMap[addr]
                val isPaired = b != null || s?.isBonded == true
                val isDiscovered = s != null
                val isAuthorized = s?.isAuthorized == true || b?.isAuthorized == true
                val connected = isReady && activeAddr == addr
                val connecting = isConnectingState && activeAddr == addr
                val compatible = (s?.hasVisteonService == true) || (b?.hasVisteonService == true) || connected
                val displayName = listOfNotNull(s?.name, b?.name)
                    .firstOrNull { it.isNotBlank() && it != "Unnamed BLE" && !it.equals(addr, ignoreCase = true) }
                    ?: b?.name?.takeIf { it.isNotBlank() }
                    ?: s?.name?.takeIf { it.isNotBlank() }
                    ?: addr

                val metaParts = buildList {
                    if (connected) add("Connected")
                    else if (connecting) add(
                        if (bs.connectionState == BleConnectionState.RECONNECTING) "Reconnecting..." else "Connecting..."
                    )
                    if (compatible) add("Visteon Dashboard")
                    add(if (isPaired) "Paired" else "Available")
                    if (isAuthorized && !connected) add("Remembered")
                    s?.rssi?.takeIf { it != 0 }?.let { add("$it dBm") }
                    add(addr)
                }

                ConnectionDeviceListItem(
                    address = addr,
                    name = displayName,
                    subtitle = metaParts.joinToString(" • "),
                    isPaired = isPaired,
                    isDiscovered = isDiscovered,
                    isDashboardCompatible = compatible,
                    isAuthorized = isAuthorized,
                    isConnected = connected,
                    isConnecting = connecting
                )
            }.sortedWith(
                compareByDescending<ConnectionDeviceListItem> { it.isConnected }
                    .thenByDescending { it.isConnecting }
                    .thenByDescending { it.isDashboardCompatible }
                    .thenByDescending { it.isPaired }
                    .thenByDescending { it.isAuthorized }
                    .thenBy { it.name.lowercase(Locale.US) }
            )
        }
    }

    fun setLiveTelemetryInspectionEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(liveTelemetryInspectionEnabled = enabled)
        VisteonBleManager.setLiveTelemetryInspectionEnabled(enabled)
        if (enabled) {
            updateLocalTelemetryPreview(VisteonNavigationBridge.navigationState.value)
            updateLocalMediaPreview(VisteonMediaManager.mediaState.value)
        }
    }

    // ---- Classic Controls ----
    fun startClassicDiscovery(): Boolean {
        if (_uiState.value.selectedTransport != VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
            selectTransport(VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM)
        }
        return BluetoothClassicManager.startDiscovery()
    }

    fun stopClassicDiscovery() = BluetoothClassicManager.stopDiscovery()

    fun connectClassicDevice(address: String, name: String?) {
        if (_uiState.value.selectedTransport != VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
            selectTransport(VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM)
        } else {
            VisteonBleManager.disconnect(manual = true)
        }
        BluetoothClassicManager.authorizeAndConnect(address, name)
        refreshEnvironmentStatus()
    }

    fun revokeAuthorization(address: String) {
        BluetoothClassicManager.revokeAuthorization(address)
        VisteonBleManager.revokeAuthorization(address)
        refreshEnvironmentStatus()
    }

    // ---- BLE Controls ----
    fun startBleScan(): Boolean {
        if (_uiState.value.selectedTransport != VisteonTransportType.BLE_GATT) {
            selectTransport(VisteonTransportType.BLE_GATT)
        }
        return VisteonBleManager.startScan()
    }

    fun stopBleScan() = VisteonBleManager.stopScan()

    fun connectBleDevice(address: String, name: String?) {
        if (_uiState.value.selectedTransport != VisteonTransportType.BLE_GATT) {
            selectTransport(VisteonTransportType.BLE_GATT)
        } else {
            BluetoothClassicManager.disconnect(manual = true)
        }
        VisteonBleManager.authorizeAndConnect(address, name)
        refreshEnvironmentStatus()
    }

    fun disconnectActiveTransport() {
        cancelActiveArtworkTransfer(sendCancelFrame = false)
        when (_uiState.value.selectedTransport) {
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM -> BluetoothClassicManager.disconnect(manual = true)
            VisteonTransportType.BLE_GATT -> VisteonBleManager.disconnect(manual = true)
        }
    }

    // ---- Debug Loopback Tests (Never fake physical READY/CONNECTED) ----
    fun runLoopbackCommand(
        commandName: String,
        args: Map<String, String> = emptyMap()
    ) {
        if (!BuildConfig.DEBUG) return
        val transport = _uiState.value.selectedTransport
        val maxBytes = if (transport == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }

        val reqId = nextId()
        val cmdBytes = BleProtocolCodec.encodeCommandEnvelope(reqId, commandName, args, maxBytes)

        val decodedCmd: ByteArray? = if (transport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
            val frame = RfcommFrameCodec.encodeFrame(cmdBytes)
            RfcommFrameDecoder().feed(frame).frames.firstOrNull()
        } else {
            val attSize = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
            val pkts = BlePacketFramer.fragment(reqId, cmdBytes, attSize)
            val reasm = BlePacketReassembler()
            var assembled: ByteArray? = null
            pkts.forEach { pkt ->
                val r = reasm.onPacketReceived(pkt)
                if (r is BlePacketReassembler.ReassemblyResult.Complete) assembled = r.payload
            }
            assembled
        }

        val result = decodedCmd?.let {
            commandDispatcher.dispatch(it, isAuthorizedSource = true)
        } ?: BleCommandResultPayload(reqId, commandName, false, BleStatusCode.MALFORMED_REQUEST, "Loopback decode error")

        val resBytes = BleProtocolCodec.encodeCommandResultEnvelope(nextId(), result, maxBytes)
        val tag = if (transport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) "RFCOMM-LOOP" else "BLE-LOOP"
        onCommandLog(tag, "IN $commandName#$reqId -> OUT ${result.code}: ${result.message}")
        appendDiagnosticLog(tag, "cmd=$commandName#$reqId -> ${result.code} (${resBytes.size} B ack)")

        if (commandName.startsWith("MEDIA_")) {
            updateLocalMediaPreview(VisteonMediaManager.mediaState.value)
            _uiState.value = _uiState.value.copy(
                mediaLoopbackSummary = "[$tag SIMULATED] $commandName#$reqId -> ${result.code}: ${result.message}"
            )
        }
    }

    fun runClassicLoopbackCommand(commandName: String = BleCommandName.PING) {
        if (!BuildConfig.DEBUG) return
        val state = VisteonNavigationBridge.navigationState.value
        val msgId = nextId()
        val report = RfcommProtocolVerificationRunner.runSelfTest(state, msgId)
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(msgId, state, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES)

        val reqId = nextId()
        val cmdBytes = BleProtocolCodec.encodeCommandEnvelope(reqId, commandName, maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES)
        val decodedCmd = RfcommFrameDecoder().feed(RfcommFrameCodec.encodeFrame(cmdBytes)).frames.firstOrNull()
        val result = decodedCmd?.let { commandDispatcher.dispatch(it, isAuthorizedSource = true) }
            ?: BleCommandResultPayload(reqId, commandName, false, BleStatusCode.MALFORMED_REQUEST, "RFCOMM loopback decode error")
        val resFrame = RfcommFrameCodec.encodeFrame(BleProtocolCodec.encodeCommandResultEnvelope(nextId(), result, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES))

        val summary = "[RFCOMM SIMULATED LOOPBACK] cmd=$commandName#$reqId -> ${result.code} (${result.message}) | ack=${resFrame.size}B"
        BluetoothClassicManager.updateLoopbackUi(summary, report)
        _uiState.value = _uiState.value.copy(
            latestOutgoingTelemetryJson = navBytes.decodeToString(),
            latestOutgoingPayloadBytes = navBytes.size
        )
        onCommandLog("RFCOMM-LOOP", "IN $commandName#$reqId -> OUT ${result.code}: ${result.message}")
        appendDiagnosticLog("RFCOMM-LOOP", summary)
    }

    fun runClassicVerificationSuite(): RfcommVerificationReport? {
        if (!BuildConfig.DEBUG) return null
        val state = VisteonNavigationBridge.navigationState.value
        val msgId = nextId()
        val report = RfcommProtocolVerificationRunner.runSelfTest(state, msgId)
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(msgId, state, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES)
        val summary = "[RFCOMM SIMULATED TEST] verdict=${if (report.overallPassed) "PASS" else "FAIL"} (${report.payloadBytes}B json -> ${report.framedBytes}B frame)"
        BluetoothClassicManager.updateLoopbackUi(summary, report)
        _uiState.value = _uiState.value.copy(
            latestOutgoingTelemetryJson = navBytes.decodeToString(),
            latestOutgoingPayloadBytes = navBytes.size
        )
        appendDiagnosticLog("RFCOMM-TEST", summary)
        return report
    }

    fun runBleLoopbackCommand(commandName: String = BleCommandName.PING) {
        if (!BuildConfig.DEBUG) return
        val reqId = nextId()
        val cmdBytes = BleProtocolCodec.encodeCommandEnvelope(reqId, commandName)
        val attSize = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
        val packets = BlePacketFramer.fragment(reqId, cmdBytes, attSize)
        val loopReasm = BlePacketReassembler()
        var assembled: ByteArray? = null
        packets.forEach { pkt ->
            val res = loopReasm.onPacketReceived(pkt)
            if (res is BlePacketReassembler.ReassemblyResult.Complete) assembled = res.payload
        }

        val dispatchResult = assembled?.let {
            commandDispatcher.dispatch(it, isAuthorizedSource = true)
        } ?: BleCommandResultPayload(reqId, commandName, false, BleStatusCode.MALFORMED_REQUEST, "BLE loopback reassembly failed")

        val dualReport = BleProtocolVerificationRunner.runDualMtuNavVerification(
            VisteonNavigationBridge.navigationState.value,
            nextId()
        )
        val resBytes = BleProtocolCodec.encodeCommandResultEnvelope(nextId(), dispatchResult)
        val resPackets = BlePacketFramer.fragment(nextId(), resBytes, attSize)
        val summary = "[BLE SIMULATED LOOPBACK | MTU=23 ATT=$attSize] cmd=$commandName#$reqId -> ${dispatchResult.code} (${dispatchResult.message}) | ack=${resBytes.size}B/${resPackets.size}pkts"

        VisteonBleManager.recordLoopbackExecution(
            summary = summary,
            report = dualReport,
            latestNavJson = BleProtocolCodec.encodeNavStateEnvelope(nextId(), VisteonNavigationBridge.navigationState.value).decodeToString(),
            packetCount = dualReport.navMtu23.fragmentsGenerated
        )
        onCommandLog("BLE-LOOP", "IN $commandName#$reqId -> OUT ${dispatchResult.code}: ${dispatchResult.message}")
        appendDiagnosticLog("BLE-LOOP", summary)
    }

    fun runBleProtocolVerificationSuite(): BleDualMtuVerificationReport? {
        if (!BuildConfig.DEBUG) return null
        val report = BleProtocolVerificationRunner.runDualMtuNavVerification(
            VisteonNavigationBridge.navigationState.value,
            nextId()
        )
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(nextId(), VisteonNavigationBridge.navigationState.value)
        val summary = "[BLE SIMULATED PROTOCOL TEST] MTU23=${if (report.navMtu23.overallPassed) "PASS" else "FAIL"} (${report.navMtu23.fragmentsGenerated}frags) | MTU247=${if (report.navMtu247.overallPassed) "PASS" else "FAIL"}"
        VisteonBleManager.recordLoopbackExecution(
            summary = summary,
            report = report,
            latestNavJson = navBytes.decodeToString(),
            packetCount = report.navMtu23.fragmentsGenerated
        )
        appendDiagnosticLog("BLE-TEST", summary)
        return report
    }

    /**
     * Debug-only loopback verification exercising media_state JSON encoding/decoding AND
     * chunked artwork transfer + SHA-256 reassembly for the selected transport (RFCOMM or BLE MTU=23).
     */
    fun runMediaAndArtworkLoopbackVerification(): Boolean {
        if (!BuildConfig.DEBUG) return false
        val transport = _uiState.value.selectedTransport
        val isBle = transport == VisteonTransportType.BLE_GATT
        val maxBytes = if (isBle) VisteonBleConstants.MAX_MESSAGE_BYTES else VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        val rawChunkBytes = if (isBle) VisteonArtworkProcessor.BLE_RAW_CHUNK_BYTES else VisteonArtworkProcessor.RFCOMM_RAW_CHUNK_BYTES

        val currentMedia = VisteonMediaManager.mediaState.value
        val mediaJsonBytes = BleProtocolCodec.encodeMediaStateEnvelope(nextId(), currentMedia, maxBytes)
        val mediaDecodedOk = try {
            val decoded = BleProtocolCodec.json.decodeFromString<BleMediaEnvelope>(mediaJsonBytes.decodeToString())
            decoded.payload.playbackState == currentMedia.playbackState.name
        } catch (_: Exception) {
            false
        }

        // Test artwork protocol either with current cached artwork OR synthetic 1.8 KB sample bytes if none
        val prepared = currentMedia.artworkId?.let { VisteonMediaManager.getPreparedArtwork(it) }
        val sampleBytes = prepared?.bytes ?: ByteArray(1800) { ((it * 31) and 0xFF).toByte() }
        val artId = prepared?.artworkId ?: VisteonArtworkProcessor.sha256Hex(sampleBytes).take(16)
        val shaFull = prepared?.sha256Full ?: VisteonArtworkProcessor.sha256Hex(sampleBytes)
        val chunks = VisteonArtworkProcessor.chunkArtworkBytes(sampleBytes, rawChunkBytes)

        val reasm = ArtworkTransferReassembler()
        var artOk = reasm.onMeta(artId, sampleBytes.size, chunks.size, shaFull)

        val framesToVerify = buildList {
            add(BleProtocolCodec.encodeArtworkMetaEnvelope(nextId(), BleArtworkMetaPayload(artId, "image/jpeg", sampleBytes.size, prepared?.width ?: 64, prepared?.height ?: 64, chunks.size, rawChunkBytes, shaFull), maxBytes))
            chunks.forEachIndexed { idx, b64 ->
                add(BleProtocolCodec.encodeArtworkChunkEnvelope(nextId(), BleArtworkChunkPayload(artId, idx, chunks.size, b64), maxBytes))
            }
            add(BleProtocolCodec.encodeArtworkEndEnvelope(nextId(), BleArtworkEndPayload(artId, "COMPLETE", chunks.size), maxBytes))
        }

        var transportFramesOk = true
        framesToVerify.forEach { jsonFrame ->
            val roundTrip = if (isBle) {
                val att = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
                val pkts = BlePacketFramer.fragment(nextId(), jsonFrame, att)
                val r = BlePacketReassembler()
                var out: ByteArray? = null
                pkts.forEach { p ->
                    val res = r.onPacketReceived(p)
                    if (res is BlePacketReassembler.ReassemblyResult.Complete) out = res.payload
                }
                out?.contentEquals(jsonFrame) == true
            } else {
                val rfFrame = RfcommFrameCodec.encodeFrame(jsonFrame)
                val res = RfcommFrameDecoder().feed(rfFrame)
                res.frames.size == 1 && res.frames[0].contentEquals(jsonFrame)
            }
            if (!roundTrip) transportFramesOk = false
        }

        chunks.forEachIndexed { idx, b64 ->
            if (!reasm.onChunk(artId, idx, chunks.size, b64)) artOk = false
        }
        val finalArt = reasm.onEnd(artId, "COMPLETE")
        artOk = artOk && finalArt.isSuccess && finalArt.getOrNull()?.contentEquals(sampleBytes) == true

        val overall = mediaDecodedOk && transportFramesOk && artOk
        val tag = if (isBle) "BLE-MTU23" else "RFCOMM"
        val sourceDesc = if (prepared != null) "real artwork ${sampleBytes.size}B" else "synthetic ${sampleBytes.size}B"
        val summary = "[$tag SIMULATED MEDIA+ARTWORK] verdict=${if (overall) "PASS" else "FAIL"} | media=${mediaJsonBytes.size}B | $sourceDesc (${chunks.size} chunks, sha256=${artOk})"
        _uiState.value = _uiState.value.copy(
            latestOutgoingMediaJson = mediaJsonBytes.decodeToString(),
            mediaLoopbackSummary = summary
        )
        appendDiagnosticLog("MEDIA-LOOP", summary)
        return overall
    }

    fun setDashboardTrackingEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(dashboardTrackingEnabled = enabled)
        val ready = activePhysicalTransport()?.isReady == true
        VisteonLocationTracker.setDashboardTrackingAuthorization(authorized = ready, enabledByUser = enabled)
        appendDiagnosticLog("VEHICLE", "Dashboard GPS tracking ${if (enabled) "enabled" else "disabled"} (sessionReady=$ready)")
    }

    fun runVehicleTelemetryLoopbackVerification(): Boolean {
        if (!BuildConfig.DEBUG) return false
        val isBle = _uiState.value.selectedTransport == VisteonTransportType.BLE_GATT
        val maxBytes = if (isBle) VisteonBleConstants.MAX_MESSAGE_BYTES else VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        val live = _uiState.value.vehicleTelemetry
        val sampleState = if (live.isLocationValid) {
            live
        } else {
            VehicleTelemetryState(
                trackingMode = VehicleTrackingMode.DASHBOARD_TRACKING_REAL_GPS,
                status = VehicleTelemetryStatus.ACTIVE,
                hasLocationPermission = true,
                isGpsAvailable = true,
                locationSource = VehicleLocationSource.REAL_GPS,
                isLocationValid = true,
                isLocationFresh = true,
                isMoving = true,
                latitude = 12.971599,
                longitude = 77.594563,
                speedMps = 13.5f,
                speedKmh = 48.6f,
                longitudinalAccelerationMps2 = 1.45f,
                bearingDegrees = 88.0f,
                horizontalAccuracyMeters = 4.2f,
                speedAccuracyMps = 0.4f,
                bearingAccuracyDegrees = 3.0f,
                fixTimestampMs = System.currentTimeMillis(),
                monotonicSampleMs = 12_000L,
                sampleAgeMs = 0L,
                isNavigating = false
            )
        }
        val staleState = sampleState.copy(
            status = VehicleTelemetryStatus.STALE,
            isLocationFresh = false,
            longitudinalAccelerationMps2 = null,
            sampleAgeMs = 6_200L
        )

        var framesOk = true
        listOf(sampleState, staleState).forEach { st ->
            val bytes = BleProtocolCodec.encodeVehicleStateEnvelope(nextId(), st, maxBytes)
            val roundTripped = if (isBle) {
                val att = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
                val pkts = BlePacketFramer.fragment(nextId(), bytes, att)
                val r = BlePacketReassembler()
                var out: ByteArray? = null
                pkts.forEach { p ->
                    val res = r.onPacketReceived(p)
                    if (res is BlePacketReassembler.ReassemblyResult.Complete) out = res.payload
                }
                out?.contentEquals(bytes) == true
            } else {
                val rf = RfcommFrameCodec.encodeFrame(bytes)
                val res = RfcommFrameDecoder().feed(rf)
                res.frames.size == 1 && res.frames[0].contentEquals(bytes)
            }
            val decoded = runCatching {
                BleProtocolCodec.json.decodeFromString<BleVehicleTelemetryEnvelope>(bytes.decodeToString())
            }.getOrNull()
            if (!roundTripped || decoded == null || decoded.payload.status != st.status.wireValue) {
                framesOk = false
            }
        }

        val activeBytes = BleProtocolCodec.encodeVehicleStateEnvelope(nextId(), sampleState, maxBytes)
        val tag = if (isBle) "BLE-MTU23" else "RFCOMM"
        val summary = "[$tag VEHICLE LOOP] verdict=${if (framesOk) "PASS" else "FAIL"} | veh_state=${activeBytes.size}B | src=${sampleState.locationSource.wireValue}"
        _uiState.value = _uiState.value.copy(
            latestOutgoingVehicleJson = activeBytes.decodeToString(),
            vehicleLoopbackSummary = summary
        )
        appendDiagnosticLog("VEH-LOOP", summary)
        return framesOk
    }

    fun runRouteLoopbackVerification(): Boolean {
        if (!BuildConfig.DEBUG) return false
        val transport = _uiState.value.selectedTransport
        val isBle = transport == VisteonTransportType.BLE_GATT
        val maxJsonBytes = if (isBle) VisteonBleConstants.MAX_MESSAGE_BYTES else VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        val rawChunkBytes = if (isBle) {
            VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES
        } else {
            VisteonRouteProcessor.RFCOMM_RAW_ROUTE_CHUNK_BYTES
        }

        val active = VisteonNavigationBridge.activeRoute.value
        val sampleRoute = active ?: run {
            // Deterministic multi-chunk polyline6 fixture when no active route is loaded
            val longPolyline = "qe{eiA~c||qC" + "_ibE_ibE".repeat(420)
            val synthDirections = DirectionsRoute(
                geometry = longPolyline,
                legs = emptyList(),
                distance = 12_450.0,
                duration = 960.0
            )
            VisteonRouteProcessor.prepareFromDirectionsRoute(
                sessionId = "sim-route-loop-1",
                revision = 1,
                route = synthDirections,
                destinationName = "Route Loopback Destination",
                destinationLat = 13.08268,
                destinationLon = 80.27072,
                originLatFallback = 12.97160,
                originLonFallback = 77.59456,
                isSimulated = true
            ) ?: return false
        }

        val chunks = VisteonRouteProcessor.chunkRouteBytes(sampleRoute.utf8Bytes, rawChunkBytes)
        val meta = BleRouteMetaPayload(
            sessionId = sampleRoute.sessionId,
            routeId = sampleRoute.routeId,
            revision = sampleRoute.revision,
            encoding = sampleRoute.encoding,
            precision = sampleRoute.precision,
            totalBytes = sampleRoute.totalBytes,
            totalChunks = chunks.size,
            maxChunkBytes = rawChunkBytes,
            sha256Full = sampleRoute.sha256Full,
            totalDistanceMeters = sampleRoute.totalDistanceMeters,
            totalDurationSeconds = sampleRoute.totalDurationSeconds,
            originLatitude = sampleRoute.originLatitude,
            originLongitude = sampleRoute.originLongitude,
            destinationLatitude = sampleRoute.destinationLatitude,
            destinationLongitude = sampleRoute.destinationLongitude,
            destinationName = sampleRoute.destinationName,
            isSimulated = sampleRoute.isSimulated,
            timestampMs = System.currentTimeMillis()
        )
        val metaBytes = BleProtocolCodec.encodeRouteMetaEnvelope(nextId(), meta, maxJsonBytes)
        val chunkFrames = chunks.mapIndexed { idx, b64 ->
            BleProtocolCodec.encodeRouteChunkEnvelope(
                nextId(),
                BleRouteChunkPayload(
                    sessionId = sampleRoute.sessionId,
                    routeId = sampleRoute.routeId,
                    revision = sampleRoute.revision,
                    sequence = idx,
                    totalChunks = chunks.size,
                    dataBase64 = b64
                ),
                maxJsonBytes
            )
        }
        val endBytes = BleProtocolCodec.encodeRouteEndEnvelope(
            nextId(),
            BleRouteEndPayload(
                sessionId = sampleRoute.sessionId,
                routeId = sampleRoute.routeId,
                revision = sampleRoute.revision,
                status = "COMPLETE",
                chunksSent = chunks.size,
                timestampMs = System.currentTimeMillis()
            ),
            maxJsonBytes
        )

        var transportOk = true
        (listOf(metaBytes) + chunkFrames + listOf(endBytes)).forEach { frame ->
            val ok = if (isBle) {
                val att = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
                val pkts = BlePacketFramer.fragment(nextId(), frame, att)
                val bleReasm = BlePacketReassembler()
                var out: ByteArray? = null
                pkts.forEach { p ->
                    val res = bleReasm.onPacketReceived(p)
                    if (res is BlePacketReassembler.ReassemblyResult.Complete) out = res.payload
                }
                out?.contentEquals(frame) == true
            } else {
                val rfFrame = RfcommFrameCodec.encodeFrame(frame)
                val res = RfcommFrameDecoder().feed(rfFrame)
                res.frames.size == 1 && res.frames[0].contentEquals(frame)
            }
            if (!ok) transportOk = false
        }

        val reasm = RouteTransferReassembler()
        var reasmOk = reasm.onMetaReceived(meta) is RouteTransferReassembler.Result.AcceptedMeta
        chunks.forEachIndexed { idx, b64 ->
            val chunkRes = reasm.onChunkReceived(
                BleRouteChunkPayload(
                    sessionId = sampleRoute.sessionId,
                    routeId = sampleRoute.routeId,
                    revision = sampleRoute.revision,
                    sequence = idx,
                    totalChunks = chunks.size,
                    dataBase64 = b64
                )
            )
            if (chunkRes !is RouteTransferReassembler.Result.AcceptedChunk) reasmOk = false
        }
        val finalRes = reasm.onEndReceived(
            BleRouteEndPayload(
                sessionId = sampleRoute.sessionId,
                routeId = sampleRoute.routeId,
                revision = sampleRoute.revision,
                status = "COMPLETE",
                chunksSent = chunks.size,
                timestampMs = System.currentTimeMillis()
            )
        )
        val reconstructedOk = finalRes is RouteTransferReassembler.Result.Complete &&
            finalRes.polyline == sampleRoute.polyline &&
            finalRes.precision == VisteonRouteProcessor.POLYLINE_PRECISION

        val overall = transportOk && reasmOk && reconstructedOk
        val tag = if (isBle) "BLE-MTU23" else "RFCOMM"
        val sourceLabel = if (active != null) "active route" else "synthetic route"
        val summary = "[$tag ROUTE LOOP] verdict=${if (overall) "PASS" else "FAIL"} | $sourceLabel rid=${sampleRoute.routeId} rev=${sampleRoute.revision} | ${sampleRoute.totalBytes}B (${chunks.size} chunks, sha256=${reconstructedOk})"
        _uiState.value = _uiState.value.copy(
            latestOutgoingRouteJson = metaBytes.decodeToString(),
            routeLoopbackSummary = summary
        )
        appendDiagnosticLog("ROUTE-LOOP", summary)
        return overall
    }

    fun runNotificationLoopbackVerification(): Boolean {
        if (!BuildConfig.DEBUG) return false
        val transport = _uiState.value.selectedTransport
        val isBle = transport == VisteonTransportType.BLE_GATT
        val maxBytes = if (isBle) VisteonBleConstants.MAX_MESSAGE_BYTES else VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        val currentNotif = VisteonNotificationManager.state.value
        val sampleEvent = currentNotif.primaryActiveAlert() ?: VisteonNotificationEvent(
            eventId = "sim-notif-loop-1",
            systemKeyHash = "loopkey001",
            packageName = "com.whatsapp",
            appName = "WhatsApp",
            appCategory = SupportedAppCategory.WHATSAPP,
            eventType = NotificationEventType.MESSAGE,
            priority = NotificationPriority.NORMAL_MESSAGE,
            sender = "Asha",
            preview = "Turn left after signal [SIM LOOPBACK]",
            groupName = "Drive Group",
            timestampMs = System.currentTimeMillis(),
            expiresAtMs = System.currentTimeMillis() + 5_000L,
            isSimulated = true
        )

        val eventJson = BleProtocolCodec.encodeNotificationEventEnvelope(
            nextId(),
            sampleEvent,
            "POST",
            currentNotif.preferences,
            maxBytes
        )
        val stateJson = BleProtocolCodec.encodeNotificationStateEnvelope(
            nextId(),
            currentNotif,
            maxBytes
        )

        // Check privacy mode filtering integrity (APP_ONLY must strip sender & preview)
        val appOnlyJson = BleProtocolCodec.encodeNotificationEventEnvelope(
            nextId(),
            sampleEvent,
            "POST",
            currentNotif.preferences.copy(privacyMode = NotificationPrivacyMode.APP_ONLY),
            maxBytes
        )
        val appOnlyDecoded = runCatching {
            BleProtocolCodec.json.decodeFromString<BleNotificationEventEnvelope>(appOnlyJson.decodeToString())
        }.getOrNull()
        val privacyOk = appOnlyDecoded != null &&
            appOnlyDecoded.payload.sender == null &&
            appOnlyDecoded.payload.preview == null &&
            appOnlyDecoded.payload.groupName == null

        var transportOk = true
        listOf(eventJson, stateJson).forEach { frame ->
            val ok = if (isBle) {
                val att = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
                val pkts = BlePacketFramer.fragment(nextId(), frame, att)
                val reasm = BlePacketReassembler()
                var out: ByteArray? = null
                pkts.forEach { p ->
                    val res = reasm.onPacketReceived(p)
                    if (res is BlePacketReassembler.ReassemblyResult.Complete) out = res.payload
                }
                out?.contentEquals(frame) == true
            } else {
                val rfFrame = RfcommFrameCodec.encodeFrame(frame)
                val res = RfcommFrameDecoder().feed(rfFrame)
                res.frames.size == 1 && res.frames[0].contentEquals(frame)
            }
            if (!ok) transportOk = false
        }

        val eventDecodedOk = runCatching {
            BleProtocolCodec.json.decodeFromString<BleNotificationEventEnvelope>(eventJson.decodeToString()).payload.eventId == sampleEvent.eventId
        }.getOrDefault(false)
        val stateDecodedOk = runCatching {
            BleProtocolCodec.json.decodeFromString<BleNotificationStateEnvelope>(stateJson.decodeToString()).type == BleMessageType.NOTIF_STATE
        }.getOrDefault(false)

        val overall = privacyOk && transportOk && eventDecodedOk && stateDecodedOk
        val tag = if (isBle) "BLE-MTU23" else "RFCOMM"
        val summary = "[$tag SIMULATED NOTIF LOOP] verdict=${if (overall) "PASS" else "FAIL"} | event=${eventJson.size}B | state=${stateJson.size}B | privacyFilter=$privacyOk"
        _uiState.value = _uiState.value.copy(
            latestOutgoingNotificationJson = eventJson.decodeToString(),
            notificationLoopbackSummary = summary
        )
        appendDiagnosticLog("NOTIF-LOOP", summary)
        return overall
    }

    fun runConsolidatedIntegrationVerification(): IntegrationVerificationReport {
        val currentTransport = _uiState.value.selectedTransport
        val navState = VisteonNavigationBridge.navigationState.value.copy(
            isNavigating = true,
            isSimulated = true,
            maneuverId = VisteonNavigationBridge.navigationState.value.maneuverId ?: "L0-S1:turn:right"
        )
        val capsPayload = buildCurrentCapabilitiesPayload()
        val devInfoBytes = runCatching {
            BleProtocolCodec.encodeDeviceInfoEnvelope(nextId(), capsPayload, VisteonBleConstants.MAX_MESSAGE_BYTES)
        }.getOrNull()
        val devInfoBle23Ok = devInfoBytes != null && roundTripBlePacket(devInfoBytes, VisteonBleConstants.DEFAULT_MTU)
        val devInfoBle247Ok = devInfoBytes != null && roundTripBlePacket(devInfoBytes, 247)
        val devInfoRfcommOk = devInfoBytes != null && roundTripRfcommFrame(devInfoBytes)
        val capabilitiesOk = devInfoBytes != null &&
            BleProtocolCodec.decodeDeviceInfo(devInfoBytes).isSuccess &&
            devInfoBle23Ok && devInfoBle247Ok && devInfoRfcommOk

        val bleDualReport = BleProtocolVerificationRunner.runDualMtuNavVerification(navState, nextId())
        val rfcommReport = RfcommProtocolVerificationRunner.runSelfTest(navState, nextId())

        val vehicleOk = runVehicleTelemetryLoopbackVerification()
        val routeOk = runRouteLoopbackVerification()
        val mediaArtOk = runMediaAndArtworkLoopbackVerification()
        val notifOk = runNotificationLoopbackVerification()

        val cmdNamesToVerify = listOf(
            BleCommandName.PING,
            BleCommandName.GET_CAPABILITIES,
            BleCommandName.GET_NAV,
            BleCommandName.GET_ROUTE,
            BleCommandName.GET_VEHICLE,
            BleCommandName.MEDIA_GET_STATE
        )
        var cmdsOk = true
        cmdNamesToVerify.forEach { cmd ->
            val reqBytes = BleProtocolCodec.encodeCommandEnvelope(nextId(), cmd, mapOf("t0" to "1000"))
            val res = commandDispatcher.dispatch(reqBytes, isAuthorizedSource = true)
            if (!res.ok && cmd != BleCommandName.GET_SYNC) cmdsOk = false
        }
        val reservedRes = commandDispatcher.dispatch(
            BleProtocolCodec.encodeCommandEnvelope(nextId(), "CALL_ANSWER"),
            isAuthorizedSource = true
        )
        if (reservedRes.ok || reservedRes.code != BleStatusCode.UNSUPPORTED_COMMAND) {
            cmdsOk = false
        }
        commandDispatcher.resetSession()

        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(nextId(), navState, VisteonBleConstants.MAX_MESSAGE_BYTES)
        val navOk = bleDualReport.overallPassed && rfcommReport.overallPassed &&
            roundTripBlePacket(navBytes, VisteonBleConstants.DEFAULT_MTU) &&
            roundTripBlePacket(navBytes, 247) &&
            roundTripRfcommFrame(navBytes)

        val report = IntegrationVerificationReport(
            capabilitiesPassed = capabilitiesOk,
            navigationPassed = navOk,
            vehicleTelemetryPassed = vehicleOk,
            routeGeometryPassed = routeOk,
            mediaAndArtworkPassed = mediaArtOk,
            notificationsPassed = notifOk,
            commandsPassed = cmdsOk,
            rfcommFramingPassed = rfcommReport.overallPassed && devInfoRfcommOk,
            bleMtu23Passed = bleDualReport.navMtu23.overallPassed && devInfoBle23Ok,
            bleMtu247Passed = bleDualReport.navMtu247.overallPassed && devInfoBle247Ok
        )
        val tag = if (currentTransport == VisteonTransportType.BLE_GATT) "BLE" else "RFCOMM"
        val summary = buildString {
            append("[FULL INTEGRATION ($tag)] ")
            append(if (report.overallPassed) "PASS" else "FAIL")
            append(" | Cap=${pf(report.capabilitiesPassed)}")
            append(" Nav=${pf(report.navigationPassed)}")
            append(" Veh=${pf(report.vehicleTelemetryPassed)}")
            append(" Rte=${pf(report.routeGeometryPassed)}")
            append(" Med=${pf(report.mediaAndArtworkPassed)}")
            append(" Notif=${pf(report.notificationsPassed)}")
            append(" Cmd=${pf(report.commandsPassed)}")
            append(" RF=${pf(report.rfcommFramingPassed)}")
            append(" MTU23=${pf(report.bleMtu23Passed)}")
            append(" MTU247=${pf(report.bleMtu247Passed)}")
        }
        _uiState.value = _uiState.value.copy(
            latestDeviceInfoJson = devInfoBytes?.decodeToString(),
            integrationVerificationSummary = summary
        )
        appendDiagnosticLog("INT-VERIFY", summary)
        return report
    }

    private fun pf(ok: Boolean): String = if (ok) "PASS" else "FAIL"

    private fun roundTripBlePacket(payload: ByteArray, mtu: Int): Boolean {
        val att = BlePacketFramer.computeAttPayloadSize(mtu)
        val pkts = BlePacketFramer.fragment(nextId(), payload, att)
        val reasm = BlePacketReassembler()
        var decoded: ByteArray? = null
        pkts.forEach { pkt ->
            val res = reasm.onPacketReceived(pkt)
            if (res is BlePacketReassembler.ReassemblyResult.Complete) decoded = res.payload
        }
        return decoded?.contentEquals(payload) == true
    }

    private fun roundTripRfcommFrame(payload: ByteArray): Boolean {
        val frame = RfcommFrameCodec.encodeFrame(payload)
        val res = RfcommFrameDecoder().feed(frame)
        return res.errors.isEmpty() && res.frames.size == 1 && res.frames[0].contentEquals(payload)
    }

    fun buildCurrentCapabilitiesPayload(): BleDeviceInfoPayload {
        val ui = _uiState.value
        val vt = VisteonLocationTracker.telemetryState.value
        val media = VisteonMediaManager.mediaState.value
        val nav = VisteonNavigationBridge.navigationState.value
        val appSettings = VisteonAppPreferences.settings.value
        val isBle = ui.selectedTransport == VisteonTransportType.BLE_GATT
        val ready = activePhysicalTransport()?.isReady == true
        return BleProtocolCodec.buildAndroidCapabilitiesPayload(
            deviceId = "visteon-android",
            model = android.os.Build.MODEL ?: "AndroidHost",
            firmwareVersion = "day6c.4-v1",
            activeTransport = ui.selectedTransport.name,
            maxMtu = if (isBle) ui.bleState.negotiatedMtu else null,
            maxMessageBytes = VisteonBleConstants.MAX_MESSAGE_BYTES,
            maxRfcommMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES,
            maxArtworkBytes = VisteonArtworkProcessor.MAX_ARTWORK_BYTES,
            maxRouteRawChunkBytes = if (isBle) VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES else VisteonRouteProcessor.RFCOMM_RAW_ROUTE_CHUNK_BYTES,
            maxArtworkRawChunkBytes = if (isBle) VisteonArtworkProcessor.BLE_RAW_CHUNK_BYTES else VisteonArtworkProcessor.RFCOMM_RAW_CHUNK_BYTES,
            availability = BleAvailabilityPayload(
                hasLocationPermission = vt.hasLocationPermission,
                hasNotificationAccess = media.hasNotificationAccess,
                isGpsAvailable = vt.isGpsAvailable,
                isNavigationActive = nav.isNavigating,
                isDashboardTrackingEnabled = ui.dashboardTrackingEnabled,
                isSimulationEnabled = appSettings.simulateNavigationEnabled,
                hasActiveMediaSession = media.isSessionActive,
                isBluetoothReady = ready
            )
        )
    }

    private fun pushDeviceInfoToTransport(
        transport: VisteonDashboardTransport,
        caps: BleDeviceInfoPayload = buildCurrentCapabilitiesPayload()
    ) {
        val maxBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val msgId = nextId()
        val encoded = BleProtocolCodec.encodeDeviceInfoEnvelope(msgId, caps, maxBytes)
        _uiState.value = _uiState.value.copy(latestDeviceInfoJson = encoded.decodeToString())
        if (transport.isReady) {
            transport.sendDeviceInfoFrame(msgId, encoded)
        }
    }

    private fun performFullStateSync(instance: VisteonDashboardTransport, reason: String) {
        pushDeviceInfoToTransport(instance)
        pushTelemetryToTransport(instance, VisteonNavigationBridge.navigationState.value, forceSend = true)
        pushVehicleStateToTransport(instance, VisteonLocationTracker.telemetryState.value, forceSend = true)
        val currentRoute = VisteonNavigationBridge.activeRoute.value
        if (currentRoute != null) {
            startRouteTransfer(instance, currentRoute, forceRestart = true)
        } else {
            pushRouteClearToTransport(instance, sessionId = null, reason = reason)
        }
        val currentMedia = VisteonMediaManager.mediaState.value
        pushMediaToTransport(instance, currentMedia, forceSend = true)
        pushNotificationStateToTransport(instance, VisteonNotificationManager.state.value, forceSend = true)
        currentMedia.artworkId?.let { artId ->
            VisteonMediaManager.getPreparedArtwork(artId)?.let { prepared ->
                startArtworkTransfer(instance, prepared)
            }
        }
    }

    // ---- Transport Callbacks ----
    override fun onTransportReady(transport: VisteonTransportType, deviceName: String) {
        if (transport != _uiState.value.selectedTransport) {
            Timber.w("Ignoring onTransportReady from inactive transport %s", transport)
            return
        }
        commandDispatcher.resetSession()
        lastSentSignature = null
        lastSentTransitionKey = null
        lastSentVehicleSignature = null
        lastSentMediaSignature = null
        lastTransferredArtworkId = null
        lastTransferredRouteKey = null
        lastSentNotifEventKey = null
        lastSentNotifStateKey = null
        hadActiveRouteOnTransport = false
        cancelActiveArtworkTransfer(sendCancelFrame = false)
        cancelActiveRouteTransfer(sendTerminalStatus = null)

        VisteonLocationTracker.setDashboardTrackingAuthorization(
            authorized = true,
            enabledByUser = _uiState.value.dashboardTrackingEnabled
        )

        appendDiagnosticLog(transport.name, "Session READY: $deviceName (pushing capabilities, nav, route, vehicle, media & notif snapshots)")
        val instance = activePhysicalTransport() ?: return
        performFullStateSync(instance, reason = "SESSION_READY_IDLE")
    }

    override fun onTransportDisconnected(transport: VisteonTransportType, reason: String) {
        if (transport == _uiState.value.selectedTransport) {
            cancelActiveArtworkTransfer(sendCancelFrame = false)
            cancelActiveRouteTransfer(sendTerminalStatus = null)
            commandDispatcher.resetSession()
            vehicleCoalesceJob?.cancel()
            pendingVehicleState = null
            lastSentSignature = null
            lastSentTransitionKey = null
            lastSentVehicleSignature = null
            lastSentMediaSignature = null
            lastTransferredArtworkId = null
            lastTransferredRouteKey = null
            hadActiveRouteOnTransport = false
            lastSentNotifEventKey = null
            lastSentNotifStateKey = null
            VisteonLocationTracker.setDashboardTrackingAuthorization(
                authorized = false,
                enabledByUser = _uiState.value.dashboardTrackingEnabled
            )
        }
    }

    override fun onInboundCommandPayload(
        transport: VisteonTransportType,
        rawJsonPayload: ByteArray,
        isAuthorizedSource: Boolean,
        sourceAddress: String?
    ): BleCommandResultPayload {
        if (transport != _uiState.value.selectedTransport) {
            return BleCommandResultPayload(0, "UNKNOWN", false, BleStatusCode.UNAUTHORIZED, "Inactive transport")
        }
        val result = commandDispatcher.dispatch(rawJsonPayload, isAuthorizedSource)
        onCommandLog(transport.name, "IN ${result.command}#${result.requestId} -> ${result.code}: ${result.message}")

        val transportInstance = activePhysicalTransport()
        if (transportInstance != null && transportInstance.isReady) {
            val resMsgId = nextId()
            val maxBytes = if (transport == VisteonTransportType.BLE_GATT) {
                VisteonBleConstants.MAX_MESSAGE_BYTES
            } else {
                VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
            }
            val encoded = BleProtocolCodec.encodeCommandResultEnvelope(resMsgId, result, maxBytes)
            transportInstance.sendCommandResultFrame(resMsgId, encoded, result.requestId)
        }
        return result
    }

    override fun onDiagnosticEvent(source: String, message: String) {
        appendDiagnosticLog(source, message)
    }

    override fun onCommandLog(source: String, entry: String) {
        val line = "${timeFormat.format(Date())} [$source] $entry"
        val updated = (_uiState.value.commandLogs + line).takeLast(VisteonBleConstants.MAX_DIAGNOSTIC_LOG_ENTRIES)
        _uiState.value = _uiState.value.copy(commandLogs = updated)
    }

    private fun observeTransports() {
        classicSubJob?.cancel()
        classicSubJob = scope.launch {
            BluetoothClassicManager.uiState.collect { classic ->
                _uiState.value = _uiState.value.copy(classicState = classic)
            }
        }
        bleSubJob?.cancel()
        bleSubJob = scope.launch {
            VisteonBleManager.uiState.collect { ble ->
                _uiState.value = _uiState.value.copy(bleState = ble)
            }
        }
    }

    private fun observeNavigationTelemetry() {
        navSubJob?.cancel()
        navSubJob = scope.launch {
            VisteonNavigationBridge.navigationState.collect { state ->
                handleNavigationStateUpdate(state)
            }
        }
    }

    private fun observeVehicleTelemetry() {
        vehicleSubJob?.cancel()
        vehicleSubJob = scope.launch {
            VisteonLocationTracker.telemetryState.collect { vehicleState ->
                _uiState.value = _uiState.value.copy(vehicleTelemetry = vehicleState)
                handleVehicleStateUpdate(vehicleState)
            }
        }
    }

    private fun handleVehicleStateUpdate(state: VehicleTelemetryState) {
        if (_uiState.value.liveTelemetryInspectionEnabled) {
            updateLocalVehiclePreview(state)
        }

        val transport = activePhysicalTransport() ?: return
        if (!transport.isReady) return
        // During active navigation, nav_state already carries fused location/speed/accel telemetry;
        // stream veh_state directly when outside navigation or when navigation is inactive/unavailable/stale.
        if (state.isNavigating && state.isLocationFresh && state.isLocationValid) {
            return
        }

        val signature = BleProtocolCodec.vehicleChangeSignature(state)
        if (signature == lastSentVehicleSignature) return

        val now = System.currentTimeMillis()
        val minInterval = VisteonClassicConstants.TELEMETRY_MIN_INTERVAL_MS
        val elapsed = now - lastVehicleSentTimeMs
        val isUrgentStatusChange = state.status != VehicleTelemetryStatus.ACTIVE || !state.isNavigating

        if (isUrgentStatusChange && elapsed >= 50L || elapsed >= minInterval) {
            vehicleCoalesceJob?.cancel()
            pendingVehicleState = null
            pushVehicleStateToTransport(transport, state, forceSend = isUrgentStatusChange)
        } else {
            pendingVehicleState = state
            if (vehicleCoalesceJob?.isActive != true) {
                vehicleCoalesceJob = scope.launch {
                    delay((minInterval - elapsed).coerceAtLeast(25L))
                    val latest = pendingVehicleState ?: return@launch
                    pendingVehicleState = null
                    val currentTransport = activePhysicalTransport()
                    if (currentTransport != null && currentTransport.isReady) {
                        pushVehicleStateToTransport(currentTransport, latest, forceSend = false)
                    }
                }
            }
        }
    }

    private fun pushVehicleStateToTransport(
        transport: VisteonDashboardTransport,
        state: VehicleTelemetryState,
        forceSend: Boolean
    ) {
        val signature = BleProtocolCodec.vehicleChangeSignature(state)
        if (!forceSend && signature == lastSentVehicleSignature) return

        val msgId = nextId()
        val maxBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val payload = try {
            BleProtocolCodec.encodeVehicleStateEnvelope(msgId, state, maxBytes)
        } catch (e: Exception) {
            appendDiagnosticLog("VEHICLE", "Encode error: ${e.message}")
            return
        }
        if (transport.sendTelemetryFrame(msgId, payload)) {
            lastSentVehicleSignature = signature
            lastVehicleSentTimeMs = System.currentTimeMillis()
            _uiState.value = _uiState.value.copy(
                latestOutgoingVehicleJson = payload.decodeToString()
            )
        }
    }

    private fun updateLocalVehiclePreview(state: VehicleTelemetryState) {
        val previewId = nextMessageId.get()
        val maxBytes = if (_uiState.value.selectedTransport == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        runCatching {
            val bytes = BleProtocolCodec.encodeVehicleStateEnvelope(previewId, state, maxBytes)
            _uiState.value = _uiState.value.copy(
                latestOutgoingVehicleJson = bytes.decodeToString()
            )
        }
    }

    private fun observeRouteLifecycle() {
        routeSubJob?.cancel()
        routeSubJob = scope.launch {
            var lastObservedRoute: PreparedRouteSnapshot? = null
            VisteonNavigationBridge.activeRoute.collect { route ->
                handleActiveRouteChanged(prev = lastObservedRoute, next = route)
                lastObservedRoute = route
            }
        }
    }

    private fun handleActiveRouteChanged(prev: PreparedRouteSnapshot?, next: PreparedRouteSnapshot?) {
        if (next == null) {
            val prevSid = prev?.sessionId ?: activeRouteSnapshotForCancel?.sessionId
            cancelActiveRouteTransfer(sendTerminalStatus = if (activeRouteTransferKey != null) "CANCELED" else null)
            lastTransferredRouteKey = null
            val transport = activePhysicalTransport()?.takeIf { it.isReady }
            if (transport != null && (hadActiveRouteOnTransport || prev != null)) {
                pushRouteClearToTransport(transport, sessionId = prevSid, reason = "NAV_ENDED_OR_CANCELED")
            }
            hadActiveRouteOnTransport = false
            _uiState.value = _uiState.value.copy(
                routeTransferProgress = RouteTransferProgress(
                    state = if (prev != null) RouteTransferState.CLEARED else RouteTransferState.IDLE,
                    sessionId = prevSid,
                    routeId = prev?.routeId,
                    revision = prev?.revision ?: 0,
                    message = if (prev != null) "Route cleared" else "No active route"
                )
            )
            return
        }

        val key = next.transferKey()
        val transport = activePhysicalTransport()?.takeIf { it.isReady }
        if (transport == null) {
            val chunks = VisteonRouteProcessor.chunkRouteBytes(
                next.utf8Bytes,
                activeTransportCandidateChunkSize()
            ).size
            _uiState.value = _uiState.value.copy(
                routeTransferProgress = RouteTransferProgress(
                    state = RouteTransferState.IDLE,
                    sessionId = next.sessionId,
                    routeId = next.routeId,
                    revision = next.revision,
                    totalBytes = next.totalBytes,
                    chunksSent = 0,
                    totalChunks = chunks,
                    routeDistanceMeters = next.totalDistanceMeters,
                    routeDurationSeconds = next.totalDurationSeconds,
                    message = "Prepared (${next.totalBytes} B); awaiting connection"
                )
            )
            return
        }

        if (key != lastTransferredRouteKey && key != activeRouteTransferKey) {
            val supersedeStatus = if (activeRouteTransferKey != null && prev?.sessionId == next.sessionId) {
                "SUPERSEDED"
            } else {
                "CANCELED"
            }
            cancelActiveRouteTransfer(sendTerminalStatus = if (activeRouteTransferKey != null) supersedeStatus else null)
            startRouteTransfer(transport, next, forceRestart = false)
        }
    }

    private fun activeTransportCandidateChunkSize(): Int {
        return if (_uiState.value.selectedTransport == VisteonTransportType.BLE_GATT) {
            VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES
        } else {
            VisteonRouteProcessor.RFCOMM_RAW_ROUTE_CHUNK_BYTES
        }
    }

    private fun observeMediaTelemetry() {
        mediaSubJob?.cancel()
        mediaSubJob = scope.launch {
            VisteonMediaManager.mediaState.collect { state ->
                _uiState.value = _uiState.value.copy(mediaState = state)
                handleMediaStateUpdate(state)
            }
        }
    }

    private fun observeNotificationTelemetry() {
        notifSubJob?.cancel()
        notifSubJob = scope.launch {
            VisteonNotificationManager.state.collect { state ->
                _uiState.value = _uiState.value.copy(notificationState = state)
                handleNotificationStateUpdate(state)
            }
        }
    }

    private fun handleNotificationStateUpdate(state: VisteonNotificationState) {
        if (_uiState.value.liveTelemetryInspectionEnabled) {
            updateLocalNotificationPreview(state)
        }

        val transport = activePhysicalTransport() ?: return
        if (!transport.isReady) return

        val op = state.lastSystemEventOp
        val changed = state.lastChangedEvent
        val now = System.currentTimeMillis()
        if (changed != null && op != null) {
            val isLifecycleClear = op == "REMOVE" || op == "EXPIRE" || op == "SYNC_CLEAR"
            // Never emit expired new alerts; allow lifecycle removals/expirations so RPi clears its popup cleanly
            if (isLifecycleClear || !changed.isExpiredAt(now)) {
                val eventKey = "$op|${changed.eventId}|${changed.eventType.name}|${changed.callState.orEmpty()}|${state.preferences.privacyMode.name}|${state.preferences.soundMode.name}"
                if (eventKey != lastSentNotifEventKey) {
                    pushNotificationEventToTransport(transport, changed, op, state.preferences, eventKey)
                }
            }
        }
        pushNotificationStateToTransport(transport, state, forceSend = false)
    }

    private fun handleMediaStateUpdate(state: VisteonMediaState) {
        if (_uiState.value.liveTelemetryInspectionEnabled) {
            updateLocalMediaPreview(state)
        }

        // Cancel in-flight artwork if track cleared or artwork changed to a different ID
        val activeArtId = activeArtworkTransferId
        if (activeArtId != null && state.artworkId != activeArtId) {
            cancelActiveArtworkTransfer(sendCancelFrame = activePhysicalTransport()?.isReady == true)
        }

        val transport = activePhysicalTransport() ?: return
        if (!transport.isReady) {
            if (!state.artworkAvailable) {
                _uiState.value = _uiState.value.copy(
                    artworkTransferProgress = ArtworkTransferProgress(
                        state = ArtworkTransferState.UNAVAILABLE,
                        message = "No artwork"
                    )
                )
            } else {
                _uiState.value = _uiState.value.copy(
                    artworkTransferProgress = ArtworkTransferProgress(
                        state = ArtworkTransferState.IDLE,
                        artworkId = state.artworkId,
                        totalBytes = state.artworkSizeBytes ?: 0,
                        message = "Prepared (${state.artworkSizeBytes ?: 0} B); awaiting connection"
                    )
                )
            }
            return
        }

        val signature = BleProtocolCodec.mediaChangeSignature(state)
        val now = System.currentTimeMillis()
        val elapsed = now - lastMediaSentTimeMs

        if (signature != lastSentMediaSignature) {
            if (elapsed >= VisteonClassicConstants.TELEMETRY_MIN_INTERVAL_MS) {
                mediaCoalesceJob?.cancel()
                pendingMediaState = null
                pushMediaToTransport(transport, state, forceSend = false)
            } else {
                pendingMediaState = state
                if (mediaCoalesceJob?.isActive != true) {
                    mediaCoalesceJob = scope.launch {
                        delay(VisteonClassicConstants.TELEMETRY_MIN_INTERVAL_MS - elapsed)
                        val latest = pendingMediaState ?: return@launch
                        pendingMediaState = null
                        val currentTransport = activePhysicalTransport()
                        if (currentTransport != null && currentTransport.isReady) {
                            pushMediaToTransport(currentTransport, latest, forceSend = false)
                        }
                    }
                }
            }
        }

        val newArtId = state.artworkId
        if (state.artworkAvailable && newArtId != null && newArtId != lastTransferredArtworkId && newArtId != activeArtworkTransferId) {
            VisteonMediaManager.getPreparedArtwork(newArtId)?.let { prepared ->
                startArtworkTransfer(transport, prepared)
            }
        } else if (!state.artworkAvailable) {
            _uiState.value = _uiState.value.copy(
                artworkTransferProgress = ArtworkTransferProgress(ArtworkTransferState.UNAVAILABLE, message = "No artwork")
            )
        }
    }

    private fun startArtworkTransfer(transport: VisteonDashboardTransport, artwork: PreparedArtwork) {
        cancelActiveArtworkTransfer(sendCancelFrame = transport.isReady && activeArtworkTransferId != null)
        activeArtworkTransferId = artwork.artworkId

        val maxJsonBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val rawChunkBytes = transport.maxArtworkRawChunkBytes()
        val chunks = VisteonArtworkProcessor.chunkArtworkBytes(artwork.bytes, rawChunkBytes)

        artworkTransferJob = scope.launch {
            var chunksSent = 0
            var completedOk = false
            try {
                _uiState.value = _uiState.value.copy(
                    artworkTransferProgress = ArtworkTransferProgress(
                        state = ArtworkTransferState.IN_PROGRESS,
                        artworkId = artwork.artworkId,
                        totalBytes = artwork.bytes.size,
                        chunksSent = 0,
                        totalChunks = chunks.size,
                        message = "Sending ${artwork.bytes.size} B (${chunks.size} chunks)..."
                    )
                )

                val metaJson = BleProtocolCodec.encodeArtworkMetaEnvelope(
                    nextId(),
                    BleArtworkMetaPayload(
                        artworkId = artwork.artworkId,
                        mimeType = artwork.mimeType,
                        totalBytes = artwork.bytes.size,
                        width = artwork.width,
                        height = artwork.height,
                        totalChunks = chunks.size,
                        maxChunkBytes = rawChunkBytes,
                        sha256Full = artwork.sha256Full
                    ),
                    maxJsonBytes
                )
                if (!sendArtworkFrameSuspending(transport, nextId(), metaJson)) {
                    throw IllegalStateException("Artwork meta send failed")
                }

                for (seq in chunks.indices) {
                    if (!isActive || !transport.isReady || activeArtworkTransferId != artwork.artworkId) {
                        throw kotlinx.coroutines.CancellationException("Artwork superseded or disconnected")
                    }
                    val chunkJson = BleProtocolCodec.encodeArtworkChunkEnvelope(
                        nextId(),
                        BleArtworkChunkPayload(
                            artworkId = artwork.artworkId,
                            sequence = seq,
                            totalChunks = chunks.size,
                            dataBase64 = chunks[seq]
                        ),
                        maxJsonBytes
                    )
                    if (!sendArtworkFrameSuspending(transport, nextId(), chunkJson)) {
                        throw IllegalStateException("Artwork chunk $seq/${chunks.size} failed")
                    }
                    chunksSent++
                    _uiState.value = _uiState.value.copy(
                        artworkTransferProgress = ArtworkTransferProgress(
                            state = ArtworkTransferState.IN_PROGRESS,
                            artworkId = artwork.artworkId,
                            totalBytes = artwork.bytes.size,
                            chunksSent = chunksSent,
                            totalChunks = chunks.size,
                            message = "Chunk $chunksSent/${chunks.size}"
                        )
                    )
                }

                val endJson = BleProtocolCodec.encodeArtworkEndEnvelope(
                    nextId(),
                    BleArtworkEndPayload(artwork.artworkId, "COMPLETE", chunksSent),
                    maxJsonBytes
                )
                completedOk = sendArtworkFrameSuspending(transport, nextId(), endJson)
                if (completedOk) {
                    lastTransferredArtworkId = artwork.artworkId
                    _uiState.value = _uiState.value.copy(
                        artworkTransferProgress = ArtworkTransferProgress(
                            state = ArtworkTransferState.COMPLETE,
                            artworkId = artwork.artworkId,
                            totalBytes = artwork.bytes.size,
                            chunksSent = chunksSent,
                            totalChunks = chunks.size,
                            message = "Complete (${artwork.bytes.size} B)"
                        )
                    )
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                if (transport.isReady) {
                    val cancelJson = BleProtocolCodec.encodeArtworkEndEnvelope(
                        nextId(),
                        BleArtworkEndPayload(artwork.artworkId, "CANCELED", chunksSent),
                        maxJsonBytes
                    )
                    transport.sendArtworkFrame(nextId(), cancelJson) {}
                }
                _uiState.value = _uiState.value.copy(
                    artworkTransferProgress = ArtworkTransferProgress(
                        state = ArtworkTransferState.CANCELED,
                        artworkId = artwork.artworkId,
                        totalBytes = artwork.bytes.size,
                        chunksSent = chunksSent,
                        totalChunks = chunks.size,
                        message = "Canceled ($chunksSent/${chunks.size})"
                    )
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    artworkTransferProgress = ArtworkTransferProgress(
                        state = ArtworkTransferState.ERROR,
                        artworkId = artwork.artworkId,
                        totalBytes = artwork.bytes.size,
                        chunksSent = chunksSent,
                        totalChunks = chunks.size,
                        message = "Error: ${e.message}"
                    )
                )
            } finally {
                if (activeArtworkTransferId == artwork.artworkId) {
                    activeArtworkTransferId = null
                }
            }
        }
    }

    private suspend fun sendArtworkFrameSuspending(
        transport: VisteonDashboardTransport,
        messageId: Int,
        jsonBytes: ByteArray
    ): Boolean = suspendCancellableCoroutine { cont ->
        val resumed = AtomicBoolean(false)
        val started = transport.sendArtworkFrame(messageId, jsonBytes) { ok ->
            if (resumed.compareAndSet(false, true) && cont.isActive) {
                cont.resume(ok)
            }
        }
        if (!started && resumed.compareAndSet(false, true) && cont.isActive) {
            cont.resume(false)
        }
    }

    private suspend fun sendRouteFrameSuspending(
        transport: VisteonDashboardTransport,
        messageId: Int,
        jsonBytes: ByteArray
    ): Boolean = suspendCancellableCoroutine { cont ->
        val resumed = AtomicBoolean(false)
        val started = transport.sendRouteFrame(messageId, jsonBytes) { ok ->
            if (resumed.compareAndSet(false, true) && cont.isActive) {
                cont.resume(ok)
            }
        }
        if (!started && resumed.compareAndSet(false, true) && cont.isActive) {
            cont.resume(false)
        }
    }

    private fun startRouteTransfer(
        transport: VisteonDashboardTransport,
        route: PreparedRouteSnapshot,
        forceRestart: Boolean
    ) {
        val key = route.transferKey()
        if (!forceRestart && (key == lastTransferredRouteKey || key == activeRouteTransferKey)) {
            return
        }
        cancelActiveRouteTransfer(sendTerminalStatus = if (activeRouteTransferKey != null) "SUPERSEDED" else null)
        activeRouteTransferKey = key
        activeRouteSnapshotForCancel = route

        val maxJsonBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val rawChunkBytes = transport.maxRouteRawChunkBytes()
        val chunks = VisteonRouteProcessor.chunkRouteBytes(route.utf8Bytes, rawChunkBytes)

        routeTransferJob = scope.launch {
            var chunksSent = 0
            try {
                _uiState.value = _uiState.value.copy(
                    routeTransferProgress = RouteTransferProgress(
                        state = RouteTransferState.IN_PROGRESS,
                        sessionId = route.sessionId,
                        routeId = route.routeId,
                        revision = route.revision,
                        totalBytes = route.totalBytes,
                        chunksSent = 0,
                        totalChunks = chunks.size,
                        routeDistanceMeters = route.totalDistanceMeters,
                        routeDurationSeconds = route.totalDurationSeconds,
                        message = "Syncing rev ${route.revision} (${route.totalBytes} B, ${chunks.size} chunks)..."
                    )
                )

                val metaJson = BleProtocolCodec.encodeRouteMetaEnvelope(
                    nextId(),
                    BleRouteMetaPayload(
                        sessionId = route.sessionId,
                        routeId = route.routeId,
                        revision = route.revision,
                        encoding = route.encoding,
                        precision = route.precision,
                        totalBytes = route.totalBytes,
                        totalChunks = chunks.size,
                        maxChunkBytes = rawChunkBytes,
                        sha256Full = route.sha256Full,
                        totalDistanceMeters = route.totalDistanceMeters,
                        totalDurationSeconds = route.totalDurationSeconds,
                        originLatitude = route.originLatitude,
                        originLongitude = route.originLongitude,
                        destinationLatitude = route.destinationLatitude,
                        destinationLongitude = route.destinationLongitude,
                        destinationName = route.destinationName,
                        isSimulated = route.isSimulated,
                        timestampMs = route.timestampMs
                    ),
                    maxJsonBytes
                )
                hadActiveRouteOnTransport = true
                _uiState.value = _uiState.value.copy(latestOutgoingRouteJson = metaJson.decodeToString())
                if (!sendRouteFrameSuspending(transport, nextId(), metaJson)) {
                    throw IllegalStateException("Route meta send failed")
                }

                for (seq in chunks.indices) {
                    if (!isActive || !transport.isReady || activeRouteTransferKey != key) {
                        throw kotlinx.coroutines.CancellationException("Route superseded or disconnected")
                    }
                    val chunkJson = BleProtocolCodec.encodeRouteChunkEnvelope(
                        nextId(),
                        BleRouteChunkPayload(
                            sessionId = route.sessionId,
                            routeId = route.routeId,
                            revision = route.revision,
                            sequence = seq,
                            totalChunks = chunks.size,
                            dataBase64 = chunks[seq]
                        ),
                        maxJsonBytes
                    )
                    if (!sendRouteFrameSuspending(transport, nextId(), chunkJson)) {
                        throw IllegalStateException("Route chunk $seq/${chunks.size} failed")
                    }
                    chunksSent++
                    _uiState.value = _uiState.value.copy(
                        routeTransferProgress = RouteTransferProgress(
                            state = RouteTransferState.IN_PROGRESS,
                            sessionId = route.sessionId,
                            routeId = route.routeId,
                            revision = route.revision,
                            totalBytes = route.totalBytes,
                            chunksSent = chunksSent,
                            totalChunks = chunks.size,
                            routeDistanceMeters = route.totalDistanceMeters,
                            routeDurationSeconds = route.totalDurationSeconds,
                            message = "Rev ${route.revision}: chunk $chunksSent/${chunks.size}"
                        )
                    )
                }

                val endJson = BleProtocolCodec.encodeRouteEndEnvelope(
                    nextId(),
                    BleRouteEndPayload(
                        sessionId = route.sessionId,
                        routeId = route.routeId,
                        revision = route.revision,
                        status = "COMPLETE",
                        chunksSent = chunksSent,
                        timestampMs = System.currentTimeMillis()
                    ),
                    maxJsonBytes
                )
                val completedOk = sendRouteFrameSuspending(transport, nextId(), endJson)
                if (completedOk) {
                    lastTransferredRouteKey = key
                    _uiState.value = _uiState.value.copy(
                        routeTransferProgress = RouteTransferProgress(
                            state = RouteTransferState.COMPLETE,
                            sessionId = route.sessionId,
                            routeId = route.routeId,
                            revision = route.revision,
                            totalBytes = route.totalBytes,
                            chunksSent = chunksSent,
                            totalChunks = chunks.size,
                            routeDistanceMeters = route.totalDistanceMeters,
                            routeDurationSeconds = route.totalDurationSeconds,
                            message = "Complete (${route.totalBytes} B, ${chunks.size} chunks)"
                        )
                    )
                    appendDiagnosticLog("ROUTE", "TX route complete sid=${route.sessionId} rid=${route.routeId} rev=${route.revision} (${route.totalBytes}B)")
                } else {
                    throw IllegalStateException("Route end send failed")
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                _uiState.value = _uiState.value.copy(
                    routeTransferProgress = RouteTransferProgress(
                        state = RouteTransferState.CANCELED,
                        sessionId = route.sessionId,
                        routeId = route.routeId,
                        revision = route.revision,
                        totalBytes = route.totalBytes,
                        chunksSent = chunksSent,
                        totalChunks = chunks.size,
                        routeDistanceMeters = route.totalDistanceMeters,
                        routeDurationSeconds = route.totalDurationSeconds,
                        message = "Canceled at $chunksSent/${chunks.size}"
                    )
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    routeTransferProgress = RouteTransferProgress(
                        state = RouteTransferState.ERROR,
                        sessionId = route.sessionId,
                        routeId = route.routeId,
                        revision = route.revision,
                        totalBytes = route.totalBytes,
                        chunksSent = chunksSent,
                        totalChunks = chunks.size,
                        routeDistanceMeters = route.totalDistanceMeters,
                        routeDurationSeconds = route.totalDurationSeconds,
                        message = "Error: ${e.message}"
                    )
                )
                appendDiagnosticLog("ROUTE", "Route transfer error: ${e.message}")
            } finally {
                if (activeRouteTransferKey == key) {
                    activeRouteTransferKey = null
                    activeRouteSnapshotForCancel = null
                }
            }
        }
    }

    private fun cancelActiveRouteTransfer(sendTerminalStatus: String?) {
        val oldKey = activeRouteTransferKey
        val oldRoute = activeRouteSnapshotForCancel
        activeRouteTransferKey = null
        activeRouteSnapshotForCancel = null
        routeTransferJob?.cancel()
        routeTransferJob = null
        if (sendTerminalStatus != null && oldKey != null && oldRoute != null) {
            activePhysicalTransport()?.takeIf { it.isReady }?.let { t ->
                val maxBytes = if (t.transportType == VisteonTransportType.BLE_GATT) {
                    VisteonBleConstants.MAX_MESSAGE_BYTES
                } else {
                    VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
                }
                val endJson = BleProtocolCodec.encodeRouteEndEnvelope(
                    nextId(),
                    BleRouteEndPayload(
                        sessionId = oldRoute.sessionId,
                        routeId = oldRoute.routeId,
                        revision = oldRoute.revision,
                        status = sendTerminalStatus,
                        chunksSent = 0,
                        timestampMs = System.currentTimeMillis()
                    ),
                    maxBytes
                )
                t.sendRouteFrame(nextId(), endJson) {}
            }
        }
    }

    private fun pushRouteClearToTransport(
        transport: VisteonDashboardTransport,
        sessionId: String?,
        reason: String
    ) {
        if (!transport.isReady) return
        val maxBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val clearJson = BleProtocolCodec.encodeRouteClearEnvelope(
            nextId(),
            BleRouteClearPayload(
                sessionId = sessionId,
                reason = reason,
                timestampMs = System.currentTimeMillis()
            ),
            maxBytes
        )
        transport.sendRouteFrame(nextId(), clearJson) {}
        _uiState.value = _uiState.value.copy(latestOutgoingRouteJson = clearJson.decodeToString())
        appendDiagnosticLog("ROUTE", "TX route_clear ($reason)")
    }

    private fun cancelActiveArtworkTransfer(sendCancelFrame: Boolean) {
        val oldId = activeArtworkTransferId
        activeArtworkTransferId = null
        artworkTransferJob?.cancel()
        artworkTransferJob = null
        if (sendCancelFrame && oldId != null) {
            activePhysicalTransport()?.takeIf { it.isReady }?.let { t ->
                val maxBytes = if (t.transportType == VisteonTransportType.BLE_GATT) {
                    VisteonBleConstants.MAX_MESSAGE_BYTES
                } else {
                    VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
                }
                val cancelJson = BleProtocolCodec.encodeArtworkEndEnvelope(
                    nextId(),
                    BleArtworkEndPayload(oldId, "CANCELED", 0),
                    maxBytes
                )
                t.sendArtworkFrame(nextId(), cancelJson) {}
            }
        }
    }

    private fun handleNavigationStateUpdate(state: VisteonNavigationState) {
        if (_uiState.value.liveTelemetryInspectionEnabled) {
            updateLocalTelemetryPreview(state)
        }

        val transport = activePhysicalTransport() ?: return
        if (!transport.isReady) return

        val signature = BleProtocolCodec.changeSignature(state)
        val transitionKey = "${state.isNavigating}|${state.isRerouting}|${state.hasArrived}|${state.isVoiceMuted}"
        val isTransition = transitionKey != lastSentTransitionKey

        if (!isTransition && signature == lastSentSignature) return

        val now = System.currentTimeMillis()
        val minInterval = VisteonClassicConstants.TELEMETRY_MIN_INTERVAL_MS
        val elapsed = now - lastSentTimeMs

        if (isTransition || elapsed >= minInterval) {
            coalesceJob?.cancel()
            pendingState = null
            pushTelemetryToTransport(transport, state, forceSend = isTransition)
        } else {
            pendingState = state
            if (coalesceJob?.isActive != true) {
                coalesceJob = scope.launch {
                    delay(minInterval - elapsed)
                    val latest = pendingState ?: return@launch
                    pendingState = null
                    val currentTransport = activePhysicalTransport()
                    if (currentTransport != null && currentTransport.isReady) {
                        pushTelemetryToTransport(currentTransport, latest, forceSend = false)
                    }
                }
            }
        }
    }

    private fun pushTelemetryToTransport(
        transport: VisteonDashboardTransport,
        state: VisteonNavigationState,
        forceSend: Boolean
    ) {
        val signature = BleProtocolCodec.changeSignature(state)
        val transitionKey = "${state.isNavigating}|${state.isRerouting}|${state.hasArrived}|${state.isVoiceMuted}"
        if (!forceSend && signature == lastSentSignature && transitionKey == lastSentTransitionKey) return

        val msgId = nextId()
        val maxBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }

        val payload = try {
            BleProtocolCodec.encodeNavStateEnvelope(msgId, state, maxBytes, VisteonLocationTracker.telemetryState.value)
        } catch (e: Exception) {
            appendDiagnosticLog("TELEMETRY", "Encode error: ${e.message}")
            return
        }

        val sent = transport.sendTelemetryFrame(msgId, payload)
        if (sent) {
            lastSentSignature = signature
            lastSentTransitionKey = transitionKey
            lastSentTimeMs = System.currentTimeMillis()
            val blePkts = if (transport.transportType == VisteonTransportType.BLE_GATT) {
                BlePacketFramer.fragment(msgId, payload, _uiState.value.bleState.attPayloadSize).size
            } else 1
            _uiState.value = _uiState.value.copy(
                latestOutgoingTelemetryJson = payload.decodeToString(),
                latestOutgoingPayloadBytes = payload.size,
                latestOutgoingBlePackets = blePkts
            )
        }
    }

    private fun pushMediaToTransport(
        transport: VisteonDashboardTransport,
        state: VisteonMediaState,
        forceSend: Boolean
    ) {
        val sig = BleProtocolCodec.mediaChangeSignature(state)
        if (!forceSend && sig == lastSentMediaSignature) return

        val msgId = nextId()
        val maxBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val payload = try {
            BleProtocolCodec.encodeMediaStateEnvelope(msgId, state, maxBytes)
        } catch (e: Exception) {
            appendDiagnosticLog("MEDIA", "Encode error: ${e.message}")
            return
        }

        val sent = transport.sendMediaStateFrame(msgId, payload)
        if (sent) {
            lastSentMediaSignature = sig
            lastMediaSentTimeMs = System.currentTimeMillis()
            _uiState.value = _uiState.value.copy(
                latestOutgoingMediaJson = payload.decodeToString()
            )
        }
    }

    private fun pushNotificationEventToTransport(
        transport: VisteonDashboardTransport,
        event: VisteonNotificationEvent,
        op: String,
        prefs: VisteonNotificationPreferences,
        eventKey: String
    ) {
        val msgId = nextId()
        val maxBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val payload = try {
            BleProtocolCodec.encodeNotificationEventEnvelope(msgId, event, op, prefs, maxBytes)
        } catch (e: Exception) {
            appendDiagnosticLog("NOTIF", "Event encode error: ${e.message}")
            return
        }
        if (transport.sendNotificationFrame(msgId, payload)) {
            lastSentNotifEventKey = eventKey
            _uiState.value = _uiState.value.copy(
                latestOutgoingNotificationJson = payload.decodeToString()
            )
            // Redacted log only (no sender or preview PII)
            appendDiagnosticLog("NOTIF", "TX $op ${event.appCategory.name} (${event.eventType.name}#${event.eventId}, prio=${event.priority.name})")
        }
    }

    private fun pushNotificationStateToTransport(
        transport: VisteonDashboardTransport,
        state: VisteonNotificationState,
        forceSend: Boolean
    ) {
        val now = System.currentTimeMillis()
        val activeCallId = state.activeCall?.takeUnless { it.isExpiredAt(now) }?.eventId.orEmpty()
        val activeMsgId = state.activeMessage?.takeUnless { it.isExpiredAt(now) }?.eventId.orEmpty()
        val stateKey = "${state.hasNotificationAccess}|$activeCallId|$activeMsgId|${state.preferences.privacyMode.name}|${state.preferences.soundMode.name}|${state.isPhoneSilentOrDnd}"
        if (!forceSend && stateKey == lastSentNotifStateKey) return

        val msgId = nextId()
        val maxBytes = if (transport.transportType == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        val payload = try {
            BleProtocolCodec.encodeNotificationStateEnvelope(msgId, state, maxBytes, now)
        } catch (e: Exception) {
            appendDiagnosticLog("NOTIF", "State encode error: ${e.message}")
            return
        }
        if (transport.sendNotificationFrame(msgId, payload)) {
            lastSentNotifStateKey = stateKey
            _uiState.value = _uiState.value.copy(
                latestOutgoingNotificationJson = payload.decodeToString()
            )
        }
    }

    private fun updateLocalNotificationPreview(state: VisteonNotificationState) {
        val previewId = nextMessageId.get()
        val maxBytes = if (_uiState.value.selectedTransport == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        try {
            val active = state.primaryActiveAlert()
            val jsonBytes = if (active != null && state.lastChangedEvent?.eventId == active.eventId) {
                BleProtocolCodec.encodeNotificationEventEnvelope(
                    previewId,
                    active,
                    state.lastSystemEventOp ?: "POST",
                    state.preferences,
                    maxBytes
                )
            } else {
                BleProtocolCodec.encodeNotificationStateEnvelope(previewId, state, maxBytes)
            }
            _uiState.value = _uiState.value.copy(
                latestOutgoingNotificationJson = jsonBytes.decodeToString()
            )
        } catch (e: Exception) {
            appendDiagnosticLog("NOTIF-PREVIEW", "Notification preview error: ${e.message}")
        }
    }

    private fun updateLocalTelemetryPreview(state: VisteonNavigationState) {
        val previewId = nextMessageId.get()
        val maxBytes = if (_uiState.value.selectedTransport == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        try {
            val jsonBytes = BleProtocolCodec.encodeNavStateEnvelope(previewId, state, maxBytes, VisteonLocationTracker.telemetryState.value)
            val blePkts = if (_uiState.value.selectedTransport == VisteonTransportType.BLE_GATT && jsonBytes.size <= VisteonBleConstants.MAX_MESSAGE_BYTES) {
                BlePacketFramer.fragment(previewId, jsonBytes, _uiState.value.bleState.attPayloadSize).size
            } else 1
            _uiState.value = _uiState.value.copy(
                latestOutgoingTelemetryJson = jsonBytes.decodeToString(),
                latestOutgoingPayloadBytes = jsonBytes.size,
                latestOutgoingBlePackets = blePkts
            )
        } catch (e: Exception) {
            appendDiagnosticLog("PREVIEW", "Telemetry preview error: ${e.message}")
        }
    }

    private fun updateLocalMediaPreview(state: VisteonMediaState) {
        val previewId = nextMessageId.get()
        val maxBytes = if (_uiState.value.selectedTransport == VisteonTransportType.BLE_GATT) {
            VisteonBleConstants.MAX_MESSAGE_BYTES
        } else {
            VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        }
        try {
            val jsonBytes = BleProtocolCodec.encodeMediaStateEnvelope(previewId, state, maxBytes)
            _uiState.value = _uiState.value.copy(
                latestOutgoingMediaJson = jsonBytes.decodeToString()
            )
        } catch (e: Exception) {
            appendDiagnosticLog("MEDIA-PREVIEW", "Media preview error: ${e.message}")
        }
    }

    private fun activePhysicalTransport(): VisteonDashboardTransport? {
        return when (_uiState.value.selectedTransport) {
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM -> BluetoothClassicManager
            VisteonTransportType.BLE_GATT -> VisteonBleManager
        }
    }

    private fun nextId(): Int = nextMessageId.getAndUpdate { if (it >= 0xFFFB) 1 else it + 1 }

    private fun appendDiagnosticLog(source: String, entry: String) {
        val line = "${timeFormat.format(Date())} [$source] $entry"
        val updated = (_uiState.value.diagnosticLogs + line).takeLast(VisteonBleConstants.MAX_DIAGNOSTIC_LOG_ENTRIES)
        _uiState.value = _uiState.value.copy(diagnosticLogs = updated)
    }
}
