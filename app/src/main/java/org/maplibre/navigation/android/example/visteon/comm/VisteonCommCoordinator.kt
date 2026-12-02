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
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkChunkPayload
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkEndPayload
import org.maplibre.navigation.android.example.visteon.ble.BleArtworkMetaPayload
import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleCommandResultPayload
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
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
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.MediaCommandHandler
import org.maplibre.navigation.android.example.visteon.ble.NavigationCommandHandler
import org.maplibre.navigation.android.example.visteon.ble.SharedPreferencesAuthorizedDeviceStore
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleManager
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleUiState
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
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

data class VisteonCommUiState(
    val selectedTransport: VisteonTransportType = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
    val isBluetoothAdapterAvailable: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val hasPermissions: Boolean = false,
    val authorizedAddresses: Set<String> = emptySet(),
    val liveTelemetryInspectionEnabled: Boolean = BuildConfig.DEBUG,
    val latestOutgoingTelemetryJson: String? = null,
    val latestOutgoingPayloadBytes: Int = 0,
    val latestOutgoingBlePackets: Int = 0,
    val latestOutgoingMediaJson: String? = null,
    val mediaState: VisteonMediaState = VisteonMediaState(),
    val artworkTransferProgress: ArtworkTransferProgress = ArtworkTransferProgress(),
    val mediaLoopbackSummary: String? = null,
    val notificationState: VisteonNotificationState = VisteonNotificationState(),
    val latestOutgoingNotificationJson: String? = null,
    val notificationLoopbackSummary: String? = null,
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
    private var mediaSubJob: Job? = null
    private var notifSubJob: Job? = null
    private var bleSubJob: Job? = null
    private var classicSubJob: Job? = null
    private var coalesceJob: Job? = null
    private var mediaCoalesceJob: Job? = null
    private var artworkTransferJob: Job? = null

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
        BluetoothClassicManager.init(app, this)
        VisteonBleManager.initWithCoordinator(app, this)
        refreshEnvironmentStatus()

        if (initialized.compareAndSet(false, true)) {
            observeTransports()
            observeNavigationTelemetry()
            observeMediaTelemetry()
            observeNotificationTelemetry()
            appendDiagnosticLog("SYSTEM", "VisteonCommCoordinator initialized (Classic RFCOMM primary + Media & Notifications ready)")
        }
    }

    fun selectTransport(transport: VisteonTransportType) {
        val current = _uiState.value.selectedTransport
        if (current == transport) return

        cancelActiveArtworkTransfer(sendCancelFrame = false)
        when (current) {
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM -> BluetoothClassicManager.disconnect(manual = true)
            VisteonTransportType.BLE_GATT -> VisteonBleManager.disconnect(manual = true)
        }

        coalesceJob?.cancel()
        mediaCoalesceJob?.cancel()
        pendingState = null
        pendingMediaState = null
        lastSentSignature = null
        lastSentTransitionKey = null
        lastSentMediaSignature = null
        lastTransferredArtworkId = null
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

        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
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

        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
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

        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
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

    // ---- Transport Callbacks ----
    override fun onTransportReady(transport: VisteonTransportType, deviceName: String) {
        if (transport != _uiState.value.selectedTransport) {
            Timber.w("Ignoring onTransportReady from inactive transport %s", transport)
            return
        }
        commandDispatcher.resetSession()
        lastSentSignature = null
        lastSentTransitionKey = null
        lastSentMediaSignature = null
        lastTransferredArtworkId = null
        lastSentNotifEventKey = null
        lastSentNotifStateKey = null
        cancelActiveArtworkTransfer(sendCancelFrame = false)

        appendDiagnosticLog(transport.name, "Session READY: $deviceName (pushing initial nav, media & non-expired notif snapshots)")
        val instance = activePhysicalTransport() ?: return
        pushTelemetryToTransport(instance, VisteonNavigationBridge.navigationState.value, forceSend = true)
        val currentMedia = VisteonMediaManager.mediaState.value
        pushMediaToTransport(instance, currentMedia, forceSend = true)
        pushNotificationStateToTransport(instance, VisteonNotificationManager.state.value, forceSend = true)
        currentMedia.artworkId?.let { artId ->
            VisteonMediaManager.getPreparedArtwork(artId)?.let { prepared ->
                startArtworkTransfer(instance, prepared)
            }
        }
    }

    override fun onTransportDisconnected(transport: VisteonTransportType, reason: String) {
        if (transport == _uiState.value.selectedTransport) {
            cancelActiveArtworkTransfer(sendCancelFrame = false)
            commandDispatcher.resetSession()
            lastSentSignature = null
            lastSentTransitionKey = null
            lastSentMediaSignature = null
            lastTransferredArtworkId = null
            lastSentNotifEventKey = null
            lastSentNotifStateKey = null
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
            BleProtocolCodec.encodeNavStateEnvelope(msgId, state, maxBytes)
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
            val jsonBytes = BleProtocolCodec.encodeNavStateEnvelope(previewId, state, maxBytes)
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
