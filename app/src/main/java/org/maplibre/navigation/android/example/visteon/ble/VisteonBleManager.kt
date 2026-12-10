package org.maplibre.navigation.android.example.visteon.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.comm.VisteonDashboardTransport
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportCallbacks
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Central Android BLE GATT Client manager for communicating with Visteon Dashboard peripherals.
 * Implements [VisteonDashboardTransport] as the alternative transport alongside Bluetooth Classic RFCOMM.
 */
@SuppressLint("MissingPermission")
object VisteonBleManager : VisteonDashboardTransport {

    override val transportType: VisteonTransportType = VisteonTransportType.BLE_GATT

    private val _uiState = MutableStateFlow(VisteonBleUiState())
    val uiState: StateFlow<VisteonBleUiState> = _uiState.asStateFlow()

    override val isReady: Boolean
        get() = _uiState.value.connectionState == BleConnectionState.READY

    override fun maxArtworkRawChunkBytes(): Int {
        return org.maplibre.navigation.android.example.visteon.media.VisteonArtworkProcessor.BLE_RAW_CHUNK_BYTES
    }

    override fun maxRouteRawChunkBytes(): Int {
        return org.maplibre.navigation.android.example.visteon.route.VisteonRouteProcessor.BLE_RAW_ROUTE_CHUNK_BYTES
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val initialized = AtomicBoolean(false)
    private val nextMessageId = AtomicInteger(1)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var transportCallbacks: VisteonTransportCallbacks? = null

    @Volatile
    private var coordinatorManaged: Boolean = false

    private var authorizedStore: AuthorizedDeviceStore? = null
    private var navSubscriptionJob: Job? = null
    private var scanTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var recoveryJob: Job? = null
    private var telemetryCoalesceJob: Job? = null

    private var gattCacheRecoveryAttempt: Int = 0
    private var readyDispatchedForConnection: Boolean = false
    private var lastDeviceInfoReadStatus: Int? = null
    private var deviceInfoReadRetryCount: Int = 0
    private var lastCccdWriteStatus: Int? = null

    private var activeGatt: BluetoothGatt? = null
    private var telemetryWriteChar: BluetoothGattCharacteristic? = null
    private var commandNotifyChar: BluetoothGattCharacteristic? = null
    private var commandResultWriteChar: BluetoothGattCharacteristic? = null
    private var deviceInfoReadChar: BluetoothGattCharacteristic? = null

    private var activeScanner: BluetoothLeScanner? = null

    @Volatile
    private var pendingAdapterOnReconnectAddress: String? = null

    @Volatile
    private var pendingAdapterOnReconnectName: String? = null

    @Volatile
    private var waitingForCommandChannelProbe: Boolean = false

    @Volatile
    private var commandChannelVerifyAttempt: Int = 0

    private var commandChannelVerifyJob: Job? = null

    private val discoveredDevices = LinkedHashMap<String, BleScanDevice>()

    private val reassembler = BlePacketReassembler()
    private val gattQueue = BleGattOperationQueue(
        onErrorEvent = { msg ->
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            appendDiagnosticLog("QUEUE: $msg")
        }
    )

    private val navHandler = object : NavigationCommandHandler {
        override fun currentNavigationState(): VisteonNavigationState {
            return VisteonNavigationBridge.navigationState.value
        }

        override fun onGetNavRequested(state: VisteonNavigationState) {
            if (_uiState.value.connectionState == BleConnectionState.READY) {
                sendTelemetryState(state, forceSend = true)
            }
        }

        override fun setMuted(muted: Boolean): NavCommandExecutionResult {
            return VisteonNavigationBridge.requestMuteChange(muted)
        }

        override fun stopNavigation(): NavCommandExecutionResult {
            return VisteonNavigationBridge.requestStopNavigation()
        }
    }

    private val commandDispatcher = BleCommandDispatcher(navHandler)

    @Volatile
    private var targetDeviceAddress: String? = null

    @Volatile
    private var targetDeviceName: String? = null

    @Volatile
    private var manualDisconnectRequested: Boolean = false

    @Volatile
    private var reconnectAttempt: Int = 0

    @Volatile
    private var hasEstablishedSession: Boolean = false

    // Telemetry coalescing & change detection state
    @Volatile
    private var lastSentSignature: String? = null

    @Volatile
    private var lastSentWasNavigating: Boolean = false

    @Volatile
    private var lastTelemetrySentMs: Long = 0L

    @Volatile
    private var pendingCoalescedState: VisteonNavigationState? = null

    override fun init(context: Context, callbacks: VisteonTransportCallbacks) {
        initWithCoordinator(context, callbacks)
    }

    fun initWithCoordinator(context: Context, callbacks: VisteonTransportCallbacks) {
        this.transportCallbacks = callbacks
        this.coordinatorManaged = true
        val app = context.applicationContext
        appContext = app
        if (authorizedStore == null) {
            authorizedStore = SharedPreferencesAuthorizedDeviceStore(app)
        }
        refreshEnvironmentStatus()
        if (initialized.compareAndSet(false, true)) {
            appendDiagnosticLog("VisteonBleManager initialized (coordinator-managed BLE Central)")
        }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (authorizedStore == null) {
            authorizedStore = SharedPreferencesAuthorizedDeviceStore(app)
        }
        refreshEnvironmentStatus()
        if (initialized.compareAndSet(false, true)) {
            if (!coordinatorManaged) {
                startObservingNavigationState()
            }
            appendDiagnosticLog("VisteonBleManager initialized (BLE Central ready)")
        }
    }

    override fun refreshEnvironmentStatus() {
        val ctx = appContext ?: return
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
        val hasPerms = BlePermissionHelper.hasAllCoreBlePermissions(ctx)
        val enabled = BlePermissionHelper.isBluetoothEnabled(ctx)
        val authAddresses = authorizedStore?.getAuthorizedAddresses() ?: emptySet()
        val bondedList = if (adapter != null && hasPerms && enabled) {
            try {
                adapter.bondedDevices.orEmpty().mapNotNull { dev ->
                    val addr = dev.address?.uppercase() ?: return@mapNotNull null
                    val auth = authAddresses.contains(addr)
                    val devType = dev.type
                    val hasVisteonUuid = try {
                        dev.uuids?.any { it.uuid == VisteonBleConstants.SERVICE_UUID } == true
                    } catch (_: SecurityException) {
                        false
                    }
                    val isBleCapable = devType == BluetoothDevice.DEVICE_TYPE_LE ||
                        devType == BluetoothDevice.DEVICE_TYPE_DUAL ||
                        devType == BluetoothDevice.DEVICE_TYPE_UNKNOWN ||
                        hasVisteonUuid ||
                        auth
                    if (!isBleCapable) return@mapNotNull null
                    val devName = try {
                        dev.name ?: addr
                    } catch (_: SecurityException) {
                        addr
                    }
                    BleScanDevice(
                        address = addr,
                        name = devName,
                        rssi = 0,
                        hasVisteonService = hasVisteonUuid,
                        isAuthorized = auth,
                        lastSeenMs = 0L,
                        isBonded = true
                    )
                }.sortedWith(
                    compareByDescending<BleScanDevice> { it.hasVisteonService }
                        .thenByDescending { it.isAuthorized }
                )
            } catch (_: SecurityException) {
                emptyList()
            }
        } else {
            emptyList()
        }

        _uiState.value = _uiState.value.copy(
            isBluetoothAdapterAvailable = adapter != null,
            isBluetoothEnabled = enabled,
            hasBlePermissions = hasPerms,
            bondedDevices = bondedList,
            authorizedAddresses = authAddresses
        )
    }

    /**
     * Synchronizes adapter state transitions from [BluetoothAdapter.ACTION_STATE_CHANGED]
     * and tears down active scanning or GATT sessions safely if Bluetooth turns OFF.
     */
    override fun onBluetoothAdapterStateChanged(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_TURNING_OFF,
            BluetoothAdapter.STATE_OFF -> {
                val hadLink = _uiState.value.connectionState != BleConnectionState.DISCONNECTED ||
                    _uiState.value.isScanning ||
                    activeGatt != null ||
                    targetDeviceAddress != null
                val resumeAddr = if (!manualDisconnectRequested && hadLink) targetDeviceAddress else null
                val resumeName = if (resumeAddr != null) (targetDeviceName ?: resumeAddr) else null
                val canAutoResume = resumeAddr != null && isAddressBonded(resumeAddr)
                if (manualDisconnectRequested) {
                    pendingAdapterOnReconnectAddress = null
                    pendingAdapterOnReconnectName = null
                } else if (canAutoResume) {
                    pendingAdapterOnReconnectAddress = resumeAddr
                    pendingAdapterOnReconnectName = resumeName
                }

                hasEstablishedSession = false
                waitingForCommandChannelProbe = false
                commandChannelVerifyJob?.cancel()
                commandChannelVerifyJob = null
                stopScan()
                synchronized(discoveredDevices) {
                    discoveredDevices.clear()
                }
                if (hadLink) {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    recoveryJob?.cancel()
                    recoveryJob = null
                    closeActiveGatt()
                    targetDeviceAddress = null
                    targetDeviceName = null
                    reassembler.reset()
                    commandDispatcher.resetSession()
                    lastSentSignature = null
                    appContext?.let { VisteonBleService.stop(it) }
                }
                _uiState.value = _uiState.value.copy(
                    isBluetoothEnabled = false,
                    isScanning = false,
                    connectionState = BleConnectionState.DISCONNECTED,
                    connectedDeviceAddress = null,
                    connectedDeviceName = null,
                    bondedDevices = emptyList(),
                    scanResults = emptyList(),
                    deviceInfo = null,
                    lastErrorMessage = null,
                    negotiatedMtu = VisteonBleConstants.DEFAULT_MTU,
                    attPayloadSize = VisteonBleConstants.MIN_ATT_PAYLOAD_BYTES,
                    lastStatusBanner = "Bluetooth adapter turned OFF"
                )
                appendDiagnosticLog(
                    if (canAutoResume) "Bluetooth adapter -> OFF (saved bonded target $resumeAddr for auto-resume)"
                    else "Bluetooth adapter state -> OFF (cleaned up scan/GATT)"
                )
            }

            BluetoothAdapter.STATE_ON -> {
                refreshEnvironmentStatus()
                _uiState.value = _uiState.value.copy(
                    isBluetoothEnabled = true,
                    lastStatusBanner = "Bluetooth adapter turned ON"
                )
                appendDiagnosticLog("Bluetooth adapter state -> ON")
                val resumeAddr = pendingAdapterOnReconnectAddress
                val resumeName = pendingAdapterOnReconnectName ?: resumeAddr
                pendingAdapterOnReconnectAddress = null
                pendingAdapterOnReconnectName = null
                if (resumeAddr != null && BleGattRecoveryPolicy.shouldAutoReconnect(manualDisconnectRequested, isAddressBonded(resumeAddr))) {
                    targetDeviceAddress = resumeAddr
                    targetDeviceName = resumeName
                    hasEstablishedSession = true
                    reconnectAttempt = 0
                    reconnectJob?.cancel()
                    reconnectJob = scope.launch {
                        delay(600L)
                        if (!manualDisconnectRequested && targetDeviceAddress == resumeAddr && isAddressBonded(resumeAddr)) {
                            appendDiagnosticLog("Resuming bonded BLE connection after Bluetooth ON -> $resumeAddr")
                            connectInternal(resumeAddr, resumeName ?: resumeAddr)
                        }
                    }
                }
            }

            else -> refreshEnvironmentStatus()
        }
    }

    fun startScan(): Boolean {
        val ctx = appContext ?: return false
        refreshEnvironmentStatus()

        if (!BlePermissionHelper.hasScanPermission(ctx)) {
            updateStatus("Missing Bluetooth scan permission")
            return false
        }

        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
        if (adapter == null || !BlePermissionHelper.isBluetoothEnabled(ctx)) {
            updateStatus("Bluetooth adapter unavailable or disabled")
            return false
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            updateStatus("BLE scanner unavailable on this device")
            return false
        }

        stopScan()
        discoveredDevices.clear()
        activeScanner = scanner

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        return try {
            scanner.startScan(null, settings, scanCallback)
            _uiState.value = _uiState.value.copy(
                isScanning = true,
                connectionState = if (_uiState.value.connectionState == BleConnectionState.DISCONNECTED) {
                    BleConnectionState.SCANNING
                } else {
                    _uiState.value.connectionState
                },
                scanResults = emptyList(),
                lastStatusBanner = "Scanning for Visteon Dashboard BLE peripherals..."
            )
            appendDiagnosticLog("BLE scan started (timeout=${VisteonBleConstants.SCAN_TIMEOUT_MS}ms)")
            scanTimeoutJob?.cancel()
            scanTimeoutJob = scope.launch {
                delay(VisteonBleConstants.SCAN_TIMEOUT_MS)
                stopScan()
            }
            true
        } catch (se: SecurityException) {
            appendDiagnosticLog("Scan SecurityException: ${se.message}")
            updateStatus("Bluetooth scan permission denied")
            false
        } catch (e: Exception) {
            appendDiagnosticLog("Scan error: ${e.message}")
            updateStatus("Failed to start BLE scan: ${e.message}")
            false
        }
    }

    fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        val scanner = activeScanner
        activeScanner = null
        val ctx = appContext
        if (scanner != null && ctx != null && BlePermissionHelper.hasScanPermission(ctx)) {
            try {
                scanner.stopScan(scanCallback)
            } catch (e: Exception) {
                Timber.w(e, "Ignoring stopScan error")
            }
        }
        val current = _uiState.value
        if (current.isScanning) {
            _uiState.value = current.copy(
                isScanning = false,
                connectionState = if (current.connectionState == BleConnectionState.SCANNING) {
                    BleConnectionState.DISCONNECTED
                } else {
                    current.connectionState
                },
                lastStatusBanner = "Scan stopped (${discoveredDevices.size} devices found)"
            )
            appendDiagnosticLog("BLE scan stopped (${discoveredDevices.size} devices)")
        }
    }

    /**
     * Records explicit user authorization for [address] and initiates a BLE GATT connection.
     */
    fun authorizeAndConnect(address: String, deviceName: String?) {
        val ctx = appContext ?: return
        if (!BlePermissionHelper.hasConnectPermission(ctx)) {
            updateStatus("Missing BLUETOOTH_CONNECT permission")
            return
        }
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
        if (adapter == null || !BlePermissionHelper.isBluetoothEnabled(ctx)) {
            updateStatus("Enable Bluetooth before connecting")
            return
        }

        stopScan()
        manualDisconnectRequested = false
        pendingAdapterOnReconnectAddress = null
        pendingAdapterOnReconnectName = null
        hasEstablishedSession = false
        reconnectAttempt = 0
        reconnectJob?.cancel()

        val normalizedAddr = address.uppercase()
        authorizedStore?.authorizeDevice(normalizedAddr, deviceName)
        targetDeviceAddress = normalizedAddr
        targetDeviceName = deviceName ?: normalizedAddr
        _uiState.value = _uiState.value.copy(
            lastErrorMessage = null,
            lastAttemptedAddress = normalizedAddr,
            lastAttemptedName = targetDeviceName
        )

        refreshScanDeviceAuthorizationFlags()
        refreshEnvironmentStatus()
        connectInternal(normalizedAddr, targetDeviceName ?: normalizedAddr)
    }

    fun revokeAuthorization(address: String) {
        val normalized = address.uppercase()
        authorizedStore?.revokeDevice(normalized)
        if (targetDeviceAddress == normalized) {
            disconnect(manual = true)
        }
        refreshScanDeviceAuthorizationFlags()
        refreshEnvironmentStatus()
        appendDiagnosticLog("Revoked device authorization: $normalized")
    }

    override fun disconnect(manual: Boolean) {
        manualDisconnectRequested = manual
        if (manual) {
            pendingAdapterOnReconnectAddress = null
            pendingAdapterOnReconnectName = null
        }
        hasEstablishedSession = false
        gattCacheRecoveryAttempt = 0
        commandChannelVerifyAttempt = 0
        waitingForCommandChannelProbe = false
        commandChannelVerifyJob?.cancel()
        commandChannelVerifyJob = null
        readyDispatchedForConnection = false
        lastDeviceInfoReadStatus = null
        deviceInfoReadRetryCount = 0
        reconnectJob?.cancel()
        reconnectJob = null
        recoveryJob?.cancel()
        recoveryJob = null
        stopScan()
        closeActiveGatt()

        targetDeviceAddress = null
        targetDeviceName = null
        reassembler.reset()
        commandDispatcher.resetSession()
        lastSentSignature = null

        appContext?.let { VisteonBleService.stop(it) }

        _uiState.value = _uiState.value.copy(
            connectionState = BleConnectionState.DISCONNECTED,
            connectedDeviceAddress = null,
            connectedDeviceName = null,
            deviceInfo = null,
            lastErrorMessage = if (manual) null else _uiState.value.lastErrorMessage,
            negotiatedMtu = VisteonBleConstants.DEFAULT_MTU,
            attPayloadSize = VisteonBleConstants.MIN_ATT_PAYLOAD_BYTES,
            lastStatusBanner = if (manual) "BLE disconnected manually" else "BLE disconnected"
        )
        transportCallbacks?.onTransportDisconnected(transportType, if (manual) "Manual disconnect" else "Disconnected")
        appendDiagnosticLog(if (manual) "Manual BLE disconnect completed" else "BLE disconnected")
    }

    fun setLiveTelemetryInspectionEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(liveTelemetryInspectionEnabled = enabled)
        if (enabled) {
            val state = VisteonNavigationBridge.navigationState.value
            val msgId = nextMessageId.getAndUpdate { if (it >= 0xFFFE) 1 else it + 1 }
            val jsonBytes = BleProtocolCodec.encodeNavStateEnvelope(msgId, state)
            val packets = BlePacketFramer.fragment(msgId, jsonBytes, _uiState.value.attPayloadSize)
            _uiState.value = _uiState.value.copy(
                latestOutgoingTelemetryJson = jsonBytes.decodeToString(),
                latestOutgoingPacketCount = packets.size
            )
            appendDiagnosticLog("Live telemetry inspection enabled (${jsonBytes.size} B, ${packets.size} pkts @ ATT=${_uiState.value.attPayloadSize})")
        }
    }

    /**
     * Runs the real dual-MTU (23 and 247) protocol verification suite against the active
     * [VisteonNavigationBridge.navigationState] snapshot without physical BLE RF hardware.
     */
    fun runProtocolVerificationSuite(): BleDualMtuVerificationReport? {
        if (!BuildConfig.DEBUG) {
            appendDiagnosticLog("Protocol verification ignored: debug builds only")
            return null
        }

        val state = VisteonNavigationBridge.navigationState.value
        val baseId = nextMessageId.getAndUpdate { if (it >= 0xFFFC) 1 else it + 2 }
        val report = BleProtocolVerificationRunner.runDualMtuNavVerification(state, baseId)

        val previewBytes = BleProtocolCodec.encodeNavStateEnvelope(baseId, state)
        val previewJson = previewBytes.decodeToString()
        val summary = buildString {
            append("[SIMULATED PROTOCOL TEST] ")
            append("MTU23=${if (report.navMtu23.overallPassed) "PASS" else "FAIL"} (${report.navMtu23.fragmentsGenerated} frags, ${report.navMtu23.originalJsonBytes}B) | ")
            append("MTU247=${if (report.navMtu247.overallPassed) "PASS" else "FAIL"} (${report.navMtu247.fragmentsGenerated} frag)")
        }

        incrementCounters { it.copy(loopbackRuns = it.loopbackRuns + 1) }
        _uiState.value = _uiState.value.copy(
            protocolVerificationReport = report,
            latestOutgoingTelemetryJson = previewJson,
            latestOutgoingPacketCount = report.navMtu23.fragmentsGenerated,
            loopbackLastSummary = summary
        )
        appendDiagnosticLog(summary)
        return report
    }

    /**
     * Debug-only loopback test exercising real encoding, MTU fragmentation, reassembly,
     * and command dispatch without any physical BLE peripheral. Never fakes CONNECTED state.
     */
    fun runLoopbackSelfTest(commandName: String = BleCommandName.PING, testMtu: Int = VisteonBleConstants.DEFAULT_MTU) {
        if (!BuildConfig.DEBUG) {
            appendDiagnosticLog("Loopback ignored: debug builds only")
            return
        }

        val attSize = BlePacketFramer.computeAttPayloadSize(testMtu)
        val cmdMsgId = nextMessageId.getAndUpdate { if (it >= 0xFFFC) 1 else it + 2 }

        // 1. Verify current navigation state at both MTU 23 and MTU 247 using the real protocol suite
        val currentNav = VisteonNavigationBridge.navigationState.value
        val dualReport = BleProtocolVerificationRunner.runDualMtuNavVerification(currentNav, cmdMsgId)
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(cmdMsgId, currentNav)

        // 2. Simulated Dashboard -> Phone command packet fragmentation -> reassembly -> dispatch -> cmd_res round trip
        val reqId = nextMessageId.getAndUpdate { if (it >= 0xFFFE) 1 else it + 1 }
        val cmdBytes = BleProtocolCodec.encodeCommandEnvelope(reqId, commandName)
        val cmdPackets = BlePacketFramer.fragment(reqId, cmdBytes, attSize)
        val loopCmdReassembler = BlePacketReassembler()
        var cmdReassembled: ByteArray? = null
        cmdPackets.forEach { pkt ->
            val res = loopCmdReassembler.onPacketReceived(pkt)
            if (res is BlePacketReassembler.ReassemblyResult.Complete) {
                cmdReassembled = res.payload
            }
        }

        val dispatchResult = cmdReassembled?.let { payload ->
            commandDispatcher.dispatch(payload, isAuthorizedSource = true)
        } ?: BleCommandResultPayload(
            requestId = reqId,
            command = commandName,
            ok = false,
            code = BleStatusCode.MALFORMED_REQUEST,
            message = "Loopback command reassembly failed"
        )

        val resMsgId = nextMessageId.getAndUpdate { if (it >= 0xFFFE) 1 else it + 1 }
        val resBytes = BleProtocolCodec.encodeCommandResultEnvelope(resMsgId, dispatchResult)
        val resPackets = BlePacketFramer.fragment(resMsgId, resBytes, attSize)

        // Refresh nav snapshot AFTER command execution (e.g., if GET_NAV/STOP_NAV ran)
        val updatedNav = VisteonNavigationBridge.navigationState.value
        val updatedNavJson = BleProtocolCodec.encodeNavStateEnvelope(cmdMsgId, updatedNav).decodeToString()

        incrementCounters { it.copy(loopbackRuns = it.loopbackRuns + 1) }

        val summary = buildString {
            append("[SIMULATED LOOPBACK | MTU=$testMtu ATT=$attSize] ")
            append("cmd=$commandName#$reqId -> ${dispatchResult.code} (${dispatchResult.message}) ")
            append("ack=${resBytes.size}B/${resPackets.size}pkts")
        }

        _uiState.value = _uiState.value.copy(
            latestOutgoingTelemetryJson = updatedNavJson,
            latestOutgoingPacketCount = dualReport.navMtu23.fragmentsGenerated,
            protocolVerificationReport = dualReport,
            loopbackLastSummary = summary
        )
        appendCommandLog("[LOOPBACK] IN $commandName#$reqId -> OUT ${dispatchResult.code}: ${dispatchResult.message}")
        appendDiagnosticLog(summary)
    }

    fun recordLoopbackExecution(
        summary: String,
        report: BleDualMtuVerificationReport?,
        latestNavJson: String,
        packetCount: Int
    ) {
        incrementCounters { it.copy(loopbackRuns = it.loopbackRuns + 1) }
        _uiState.value = _uiState.value.copy(
            protocolVerificationReport = report ?: _uiState.value.protocolVerificationReport,
            latestOutgoingTelemetryJson = latestNavJson,
            latestOutgoingPacketCount = packetCount,
            loopbackLastSummary = summary
        )
    }

    override fun release() {
        navSubscriptionJob?.cancel()
        navSubscriptionJob = null
        telemetryCoalesceJob?.cancel()
        disconnect(manual = true)
        initialized.set(false)
    }

    override fun sendTelemetryFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        val gatt = activeGatt ?: return false
        val writeChar = telemetryWriteChar ?: return false
        if (!isReady) return false

        val packets = try {
            BlePacketFramer.fragment(messageId, jsonBytes, _uiState.value.attPayloadSize)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            appendDiagnosticLog("BLE telemetry fragment error: ${e.message}")
            return false
        }

        _uiState.value = _uiState.value.copy(
            latestOutgoingTelemetryJson = jsonBytes.decodeToString(),
            latestOutgoingPacketCount = packets.size
        )

        val writeType = resolveWriteType(writeChar)
        val groupItems = packets.mapIndexed { idx, packet ->
            val isLast = idx == packets.lastIndex
            BleGattOperationQueue.GroupItem(
                tag = "nav#$messageId[${idx + 1}/${packets.size}]",
                execute = { writeCharacteristicCompat(gatt, writeChar, packet, writeType) },
                onDone = { success ->
                    if (success) {
                        incrementCounters {
                            it.copy(
                                txPackets = it.txPackets + 1,
                                txMessages = if (isLast) it.txMessages + 1 else it.txMessages
                            )
                        }
                    } else {
                        incrementCounters { it.copy(txErrors = it.txErrors + 1) }
                    }
                }
            )
        }
        return gattQueue.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.TELEMETRY,
            groupId = messageId,
            operations = groupItems
        )
    }

    override fun sendCommandResultFrame(messageId: Int, resultJsonBytes: ByteArray, requestId: Int): Boolean {
        val gatt = activeGatt ?: return false
        val resultChar = commandResultWriteChar ?: return false
        if (!isReady) return false

        val packets = try {
            BlePacketFramer.fragment(messageId, resultJsonBytes, _uiState.value.attPayloadSize)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            appendDiagnosticLog("Failed fragmenting cmd_res: ${e.message}")
            return false
        }

        val writeType = resolveWriteType(resultChar)
        val groupItems = packets.mapIndexed { idx, pkt ->
            BleGattOperationQueue.GroupItem(
                tag = "cmd_res#$requestId[${idx + 1}/${packets.size}]",
                execute = { writeCharacteristicCompat(gatt, resultChar, pkt, writeType) },
                onDone = { success ->
                    if (success) {
                        incrementCounters { it.copy(txPackets = it.txPackets + 1) }
                    } else {
                        incrementCounters { it.copy(txErrors = it.txErrors + 1) }
                    }
                }
            )
        }
        return gattQueue.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.CONTROL,
            groupId = requestId,
            operations = groupItems
        )
    }

    override fun sendDeviceInfoFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        return sendAtomicTelemetryFrame(messageId, jsonBytes, BleGattOperationQueue.Priority.CONTROL, "dev_info")
    }

    override fun sendMediaStateFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        return sendAtomicTelemetryFrame(messageId, jsonBytes, BleGattOperationQueue.Priority.TELEMETRY, "media")
    }

    override fun sendNotificationFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        return sendAtomicTelemetryFrame(messageId, jsonBytes, BleGattOperationQueue.Priority.NOTIFICATION, "notif")
    }

    private fun sendAtomicTelemetryFrame(
        messageId: Int,
        jsonBytes: ByteArray,
        priority: BleGattOperationQueue.Priority,
        tag: String,
        allowDuringProbe: Boolean = false
    ): Boolean {
        val gatt = activeGatt ?: return false
        val writeChar = telemetryWriteChar ?: return false
        if (!isReady && !(allowDuringProbe && waitingForCommandChannelProbe)) return false

        val packets = try {
            BlePacketFramer.fragment(messageId, jsonBytes, _uiState.value.attPayloadSize)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            appendDiagnosticLog("BLE $tag fragment error: ${e.message}")
            return false
        }

        val writeType = resolveWriteType(writeChar)
        val groupItems = packets.mapIndexed { idx, packet ->
            val isLast = idx == packets.lastIndex
            BleGattOperationQueue.GroupItem(
                tag = "$tag#$messageId[${idx + 1}/${packets.size}]",
                execute = { writeCharacteristicCompat(gatt, writeChar, packet, writeType) },
                onDone = { success ->
                    if (success) {
                        incrementCounters {
                            it.copy(
                                txPackets = it.txPackets + 1,
                                txMessages = if (isLast) it.txMessages + 1 else it.txMessages
                            )
                        }
                    } else {
                        incrementCounters { it.copy(txErrors = it.txErrors + 1) }
                    }
                }
            )
        }
        return gattQueue.enqueueAtomicGroup(
            priority = priority,
            groupId = messageId,
            operations = groupItems
        )
    }

    override fun sendArtworkFrame(messageId: Int, jsonBytes: ByteArray, onComplete: (Boolean) -> Unit): Boolean {
        return sendFragmentedCallbackFrame(
            tagPrefix = "art",
            priority = BleGattOperationQueue.Priority.ARTWORK,
            messageId = messageId,
            jsonBytes = jsonBytes,
            onComplete = onComplete
        )
    }

    override fun sendRouteFrame(messageId: Int, jsonBytes: ByteArray, onComplete: (Boolean) -> Unit): Boolean {
        return sendFragmentedCallbackFrame(
            tagPrefix = "rte",
            priority = BleGattOperationQueue.Priority.ROUTE,
            messageId = messageId,
            jsonBytes = jsonBytes,
            onComplete = onComplete
        )
    }

    private fun sendFragmentedCallbackFrame(
        tagPrefix: String,
        priority: BleGattOperationQueue.Priority,
        messageId: Int,
        jsonBytes: ByteArray,
        onComplete: (Boolean) -> Unit
    ): Boolean {
        val gatt = activeGatt ?: run {
            onComplete(false)
            return false
        }
        val writeChar = telemetryWriteChar ?: run {
            onComplete(false)
            return false
        }
        if (!isReady) {
            onComplete(false)
            return false
        }

        val packets = try {
            BlePacketFramer.fragment(messageId, jsonBytes, _uiState.value.attPayloadSize)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            appendDiagnosticLog("BLE $tagPrefix fragment error: ${e.message}")
            onComplete(false)
            return false
        }

        val writeType = resolveWriteType(writeChar)
        val callbackInvoked = AtomicBoolean(false)
        val groupItems = packets.mapIndexed { idx, packet ->
            val isLast = idx == packets.lastIndex
            BleGattOperationQueue.GroupItem(
                tag = "$tagPrefix#$messageId[${idx + 1}/${packets.size}]",
                execute = { writeCharacteristicCompat(gatt, writeChar, packet, writeType) },
                onDone = { success ->
                    if (success) {
                        incrementCounters {
                            it.copy(
                                txPackets = it.txPackets + 1,
                                txMessages = if (isLast) it.txMessages + 1 else it.txMessages
                            )
                        }
                        if (isLast && callbackInvoked.compareAndSet(false, true)) {
                            onComplete(true)
                        }
                    } else {
                        incrementCounters { it.copy(txErrors = it.txErrors + 1) }
                        if (callbackInvoked.compareAndSet(false, true)) {
                            onComplete(false)
                        }
                    }
                }
            )
        }
        val enqueued = gattQueue.enqueueAtomicGroup(
            priority = priority,
            groupId = messageId,
            operations = groupItems
        )
        if (!enqueued && callbackInvoked.compareAndSet(false, true)) {
            onComplete(false)
        }
        return enqueued
    }

    private fun startObservingNavigationState() {
        navSubscriptionJob?.cancel()
        navSubscriptionJob = scope.launch {
            VisteonNavigationBridge.navigationState.collect { state ->
                onNavigationStateChanged(state)
            }
        }
    }

    private fun onNavigationStateChanged(state: VisteonNavigationState) {
        val ui = _uiState.value
        val signature = BleProtocolCodec.changeSignature(state)
        val navTransition = state.isNavigating != lastSentWasNavigating

        // Always update inspection JSON locally if inspection toggle is enabled
        if (ui.liveTelemetryInspectionEnabled) {
            val previewId = nextMessageId.get()
            val previewJson = BleProtocolCodec.encodeNavStateEnvelope(previewId, state)
            val previewPackets = BlePacketFramer.fragment(previewId, previewJson, ui.attPayloadSize)
            _uiState.value = _uiState.value.copy(
                latestOutgoingTelemetryJson = previewJson.decodeToString(),
                latestOutgoingPacketCount = previewPackets.size
            )
        }

        if (ui.connectionState != BleConnectionState.READY) {
            return
        }

        if (!navTransition && signature == lastSentSignature) {
            return
        }

        val now = System.currentTimeMillis()
        val elapsed = now - lastTelemetrySentMs
        if (navTransition || elapsed >= VisteonBleConstants.TELEMETRY_MIN_INTERVAL_MS) {
            telemetryCoalesceJob?.cancel()
            pendingCoalescedState = null
            sendTelemetryState(state, forceSend = navTransition)
        } else {
            pendingCoalescedState = state
            if (telemetryCoalesceJob?.isActive != true) {
                val waitMs = VisteonBleConstants.TELEMETRY_MIN_INTERVAL_MS - elapsed
                telemetryCoalesceJob = scope.launch {
                    delay(waitMs)
                    val latest = pendingCoalescedState ?: return@launch
                    pendingCoalescedState = null
                    if (_uiState.value.connectionState == BleConnectionState.READY) {
                        sendTelemetryState(latest, forceSend = false)
                    }
                }
            }
        }
    }

    private fun sendTelemetryState(state: VisteonNavigationState, forceSend: Boolean) {
        val gatt = activeGatt ?: return
        val writeChar = telemetryWriteChar ?: return
        if (_uiState.value.connectionState != BleConnectionState.READY) return

        val signature = BleProtocolCodec.changeSignature(state)
        if (!forceSend && signature == lastSentSignature) {
            return
        }

        val msgId = nextMessageId.getAndUpdate { if (it >= 0xFFFE) 1 else it + 1 }
        val payload = try {
            BleProtocolCodec.encodeNavStateEnvelope(msgId, state)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            appendDiagnosticLog("Telemetry encode failed: ${e.message}")
            return
        }

        val attPayload = _uiState.value.attPayloadSize
        val packets = BlePacketFramer.fragment(msgId, payload, attPayload)

        lastSentSignature = signature
        lastSentWasNavigating = state.isNavigating
        lastTelemetrySentMs = System.currentTimeMillis()

        _uiState.value = _uiState.value.copy(
            latestOutgoingTelemetryJson = payload.decodeToString(),
            latestOutgoingPacketCount = packets.size
        )

        val writeType = resolveWriteType(writeChar)
        val groupItems = packets.mapIndexed { idx, packet ->
            val isLast = idx == packets.lastIndex
            BleGattOperationQueue.GroupItem(
                tag = "nav#$msgId[${idx + 1}/${packets.size}]",
                execute = { writeCharacteristicCompat(gatt, writeChar, packet, writeType) },
                onDone = { success ->
                    if (success) {
                        incrementCounters {
                            it.copy(
                                txPackets = it.txPackets + 1,
                                txMessages = if (isLast) it.txMessages + 1 else it.txMessages
                            )
                        }
                    } else {
                        incrementCounters { it.copy(txErrors = it.txErrors + 1) }
                    }
                }
            )
        }
        gattQueue.enqueueAtomicGroup(
            priority = BleGattOperationQueue.Priority.TELEMETRY,
            groupId = msgId,
            operations = groupItems
        )
    }

    private fun connectInternal(address: String, displayName: String, resetRecoveryCounter: Boolean = true) {
        val ctx = appContext ?: return
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx) ?: return
        recoveryJob?.cancel()
        recoveryJob = null
        commandChannelVerifyJob?.cancel()
        commandChannelVerifyJob = null
        waitingForCommandChannelProbe = false
        if (resetRecoveryCounter) {
            gattCacheRecoveryAttempt = 0
            commandChannelVerifyAttempt = 0
        }
        readyDispatchedForConnection = false
        lastDeviceInfoReadStatus = null
        deviceInfoReadRetryCount = 0
        lastCccdWriteStatus = null
        closeActiveGatt()

        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            updateStatus("Invalid Bluetooth MAC address: $address")
            return
        }

        reassembler.reset()
        commandDispatcher.resetSession()

        _uiState.value = _uiState.value.copy(
            connectionState = BleConnectionState.CONNECTING,
            connectedDeviceAddress = address,
            connectedDeviceName = displayName,
            negotiatedMtu = VisteonBleConstants.DEFAULT_MTU,
            attPayloadSize = VisteonBleConstants.MIN_ATT_PAYLOAD_BYTES,
            lastStatusBanner = "Connecting to $displayName..."
        )
        appendDiagnosticLog("Connecting GATT -> $displayName ($address)")

        mainHandler.post {
            activeGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(ctx, false, gattCallback)
            }
        }
    }

    private fun closeActiveGatt() {
        val gatt = activeGatt
        activeGatt = null
        gattQueue.clear()
        clearCachedCharacteristicRefs()
        if (gatt != null) {
            try {
                gatt.disconnect()
            } catch (_: Exception) {
            }
            try {
                gatt.close()
            } catch (_: Exception) {
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach(::handleScanResult)
        }

        override fun onScanFailed(errorCode: Int) {
            appendDiagnosticLog("BLE scan failed with code=$errorCode")
            _uiState.value = _uiState.value.copy(
                isScanning = false,
                connectionState = BleConnectionState.ERROR,
                lastStatusBanner = "BLE scan failed (error $errorCode)"
            )
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val address = device.address ?: return
        val serviceUuids = result.scanRecord?.serviceUuids ?: emptyList()
        val hasVisteonUuid = serviceUuids.contains(ParcelUuid(VisteonBleConstants.SERVICE_UUID))
        val name = result.scanRecord?.deviceName ?: device.name ?: "Unnamed BLE"

        // Filter out completely unnamed non-Visteon beacons to keep list readable
        if (!hasVisteonUuid && name == "Unnamed BLE") {
            return
        }

        val normalized = address.uppercase()
        val entry = BleScanDevice(
            address = normalized,
            name = name,
            rssi = result.rssi,
            hasVisteonService = hasVisteonUuid,
            isAuthorized = authorizedStore?.isAuthorized(normalized) == true,
            lastSeenMs = System.currentTimeMillis()
        )
        synchronized(discoveredDevices) {
            discoveredDevices[normalized] = entry
            val sorted = discoveredDevices.values.sortedWith(
                compareByDescending<BleScanDevice> { it.hasVisteonService }
                    .thenByDescending { it.isAuthorized }
                    .thenByDescending { it.rssi }
            )
            _uiState.value = _uiState.value.copy(scanResults = sorted)
        }
    }

    private fun refreshScanDeviceAuthorizationFlags() {
        synchronized(discoveredDevices) {
            val updated = discoveredDevices.mapValues { (addr, dev) ->
                dev.copy(isAuthorized = authorizedStore?.isAuthorized(addr) == true)
            }
            discoveredDevices.clear()
            discoveredDevices.putAll(updated)
            _uiState.value = _uiState.value.copy(scanResults = discoveredDevices.values.toList())
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) {
                appendDiagnosticLog("Ignoring onConnectionStateChange from obsolete GATT instance")
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                appendDiagnosticLog("GATT link error status=$status newState=$newState")
                handleUnexpectedDisconnect("GATT status $status")
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                reconnectAttempt = 0
                reconnectJob?.cancel()
                appendDiagnosticLog("GATT connected; negotiating MTU=${VisteonBleConstants.TARGET_MTU}")
                _uiState.value = _uiState.value.copy(
                    connectionState = BleConnectionState.DISCOVERING,
                    lastStatusBanner = "Connected; negotiating MTU..."
                )

                // Step 1: Request larger MTU with safe fallback to 23
                gattQueue.enqueue(
                    tag = "requestMtu",
                    priority = BleGattOperationQueue.Priority.CONTROL,
                    execute = {
                        val started = gatt.requestMtu(VisteonBleConstants.TARGET_MTU)
                        if (!started) {
                            appendDiagnosticLog("requestMtu failed to initiate; keeping MTU=23")
                        }
                        started
                    },
                    onDone = {
                        discoverServicesStep(gatt)
                    }
                )
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                appendDiagnosticLog("GATT disconnected (status=$status)")
                if (manualDisconnectRequested) {
                    disconnect(manual = true)
                } else {
                    handleUnexpectedDisconnect("Peripheral disconnected (status=$status)")
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) return
            val effectiveMtu = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= VisteonBleConstants.DEFAULT_MTU) {
                mtu
            } else {
                VisteonBleConstants.DEFAULT_MTU
            }
            val attPayload = BlePacketFramer.computeAttPayloadSize(effectiveMtu)
            _uiState.value = _uiState.value.copy(
                negotiatedMtu = effectiveMtu,
                attPayloadSize = attPayload
            )
            appendDiagnosticLog("MTU negotiated: $effectiveMtu (ATT payload=$attPayload B, status=$status)")
            gattQueue.onOperationCompleted(true)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) {
                appendDiagnosticLog("Ignoring onServicesDiscovered from obsolete GATT instance")
                return
            }
            val ok = status == BluetoothGatt.GATT_SUCCESS
            gattQueue.onOperationCompleted(ok, "discoverServices status=$status")
            if (!ok) {
                handleUnexpectedDisconnect("Service discovery failed ($status)")
                return
            }

            val service = gatt.getService(VisteonBleConstants.SERVICE_UUID)
            if (service == null) {
                if (gattCacheRecoveryAttempt == 0 && !manualDisconnectRequested) {
                    attemptGattCacheRecovery(
                        gatt,
                        "Visteon BLE service missing on discovery (refreshing potential stale cache)"
                    )
                    return
                }
                if (hasEstablishedSession && !manualDisconnectRequested) {
                    handleUnexpectedDisconnect("Visteon BLE service temporarily unavailable (peripheral restarting)")
                    return
                }
                val devName = targetDeviceName ?: gatt.device?.address ?: "Device"
                val devAddr = targetDeviceAddress
                appendDiagnosticLog("Visteon BLE Service ${VisteonBleConstants.SERVICE_UUID} not found")
                disconnect(manual = true)
                _uiState.value = _uiState.value.copy(
                    lastErrorMessage = "$devName is not a compatible Visteon dashboard",
                    lastAttemptedAddress = devAddr,
                    lastAttemptedName = devName,
                    lastStatusBanner = "Connected device does not expose Visteon BLE service"
                )
                return
            }

            telemetryWriteChar = service.getCharacteristic(VisteonBleConstants.CHAR_TELEMETRY_WRITE_UUID)
            commandNotifyChar = service.getCharacteristic(VisteonBleConstants.CHAR_COMMAND_NOTIFY_UUID)
            commandResultWriteChar = service.getCharacteristic(VisteonBleConstants.CHAR_COMMAND_RESULT_WRITE_UUID)
            deviceInfoReadChar = service.getCharacteristic(VisteonBleConstants.CHAR_DEVICE_INFO_READ_UUID)

            if (telemetryWriteChar == null || commandNotifyChar == null || commandResultWriteChar == null) {
                val devName = targetDeviceName ?: gatt.device?.address ?: "Device"
                val devAddr = targetDeviceAddress
                appendDiagnosticLog("Required Visteon characteristics missing on GATT server")
                disconnect(manual = true)
                _uiState.value = _uiState.value.copy(
                    lastErrorMessage = "$devName is missing required Visteon dashboard services",
                    lastAttemptedAddress = devAddr,
                    lastAttemptedName = devName,
                    lastStatusBanner = "Missing required Visteon GATT characteristics"
                )
                return
            }

            subscribeToCommandNotifications(gatt, commandNotifyChar!!) {
                appendDiagnosticLog("Subscribed to Dashboard command notifications")
                val infoChar = deviceInfoReadChar
                if (infoChar != null) {
                    deviceInfoReadRetryCount = 0
                    readDeviceInfoStep(gatt, infoChar)
                } else {
                    verifyCommandChannelReady(gatt)
                }
            }
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt) || manualDisconnectRequested) {
                return
            }
            appendDiagnosticLog("GATT Service Changed received; clearing cached handles and rediscovering")
            gattQueue.clear()
            discoverServicesStep(gatt)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) {
                appendDiagnosticLog("Ignoring onDescriptorWrite from obsolete GATT instance")
                return
            }
            if (descriptor.uuid != VisteonBleConstants.CCCD_UUID) return
            lastCccdWriteStatus = status
            gattQueue.onOperationCompleted(status == BluetoothGatt.GATT_SUCCESS, "CCCD write status=$status")
        }

        private fun readDeviceInfoStep(gatt: BluetoothGatt, infoChar: BluetoothGattCharacteristic) {
            lastDeviceInfoReadStatus = null
            gattQueue.enqueue(
                tag = "readDeviceInfo",
                priority = BleGattOperationQueue.Priority.CONTROL,
                execute = { gatt.readCharacteristic(infoChar) },
                onDone = { success ->
                    if (success) {
                        if (BleGattRecoveryPolicy.shouldCompleteReadyOnReadDone(
                                readSuccess = true,
                                callbackGattId = gatt,
                                activeGattId = activeGatt,
                                manualDisconnectRequested = manualDisconnectRequested
                            )
                        ) {
                            verifyCommandChannelReady(gatt)
                        }
                    } else {
                        val action = BleGattRecoveryPolicy.resolveDeviceInfoReadOutcome(
                            readStatus = lastDeviceInfoReadStatus,
                            retriesSoFar = deviceInfoReadRetryCount,
                            callbackGattId = gatt,
                            activeGattId = activeGatt,
                            manualDisconnectRequested = manualDisconnectRequested
                        )
                        when (action) {
                            BleGattRecoveryPolicy.DeviceInfoFailureAction.RETRY_READ -> {
                                deviceInfoReadRetryCount++
                                appendDiagnosticLog(
                                    "Retrying DeviceInfo read (#$deviceInfoReadRetryCount, status=$lastDeviceInfoReadStatus)"
                                )
                                readDeviceInfoStep(gatt, infoChar)
                            }
                            BleGattRecoveryPolicy.DeviceInfoFailureAction.RECOVER_INVALID_HANDLE -> {
                                attemptGattCacheRecovery(
                                    gatt,
                                    "readDeviceInfo invalid handle status=$lastDeviceInfoReadStatus"
                                )
                            }
                            BleGattRecoveryPolicy.DeviceInfoFailureAction.FAIL_DISCONNECT -> {
                                val reason = "Device Info read failed (status=$lastDeviceInfoReadStatus)"
                                appendDiagnosticLog(reason)
                                handleUnexpectedDisconnect(reason)
                            }
                            BleGattRecoveryPolicy.DeviceInfoFailureAction.COMPLETE_READY -> {
                                verifyCommandChannelReady(gatt)
                            }
                            BleGattRecoveryPolicy.DeviceInfoFailureAction.IGNORE -> Unit
                        }
                    }
                }
            )
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) return
            val value = characteristic.value ?: ByteArray(0)
            handleDeviceInfoRead(characteristic, value, status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) return
            handleDeviceInfoRead(characteristic, value, status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) return
            val ok = status == BluetoothGatt.GATT_SUCCESS
            gattQueue.onOperationCompleted(ok, "charWrite ${characteristic.uuid} status=$status")
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) return
            val value = characteristic.value ?: return
            handleIncomingCommandNotification(gatt, characteristic, value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) return
            handleIncomingCommandNotification(gatt, characteristic, value)
        }
    }

    private fun clearCachedCharacteristicRefs() {
        telemetryWriteChar = null
        commandNotifyChar = null
        commandResultWriteChar = null
        deviceInfoReadChar = null
    }

    @Suppress("DiscouragedPrivateApi")
    private fun tryRefreshDeviceCache(gatt: BluetoothGatt): Boolean {
        return try {
            val refreshMethod = gatt.javaClass.getMethod("refresh")
            (refreshMethod.invoke(gatt) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun attemptGattCacheRecovery(gatt: BluetoothGatt, reason: String) {
        val action = BleGattRecoveryPolicy.nextRecoveryAction(
            attemptCountSoFar = gattCacheRecoveryAttempt,
            manualDisconnectRequested = manualDisconnectRequested
        )
        when (action) {
            BleGattRecoveryPolicy.RecoveryAction.CANCELLED -> {
                appendDiagnosticLog("GATT cache recovery cancelled due to manual disconnect")
            }
            BleGattRecoveryPolicy.RecoveryAction.REDISCOVER_SERVICES -> {
                gattCacheRecoveryAttempt++
                val refreshed = tryRefreshDeviceCache(gatt)
                appendDiagnosticLog(
                    "GATT cache recovery #1 (rediscover, gattRefresh=$refreshed) for $reason"
                )
                _uiState.value = _uiState.value.copy(
                    connectionState = BleConnectionState.DISCOVERING,
                    lastStatusBanner = "Refreshing GATT services..."
                )
                gattQueue.clear()
                recoveryJob?.cancel()
                recoveryJob = scope.launch {
                    if (refreshed) delay(250L)
                    if (!manualDisconnectRequested && BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) {
                        discoverServicesStep(gatt)
                    }
                }
            }
            BleGattRecoveryPolicy.RecoveryAction.RECONNECT_CLEAN -> {
                gattCacheRecoveryAttempt++
                val addr = targetDeviceAddress
                val name = targetDeviceName ?: addr
                if (addr == null) {
                    handleUnexpectedDisconnect("$reason (missing target address)")
                    return
                }
                appendDiagnosticLog("GATT cache recovery #2 (clean bond-preserving reconnect) for $reason")
                _uiState.value = _uiState.value.copy(
                    connectionState = BleConnectionState.RECONNECTING,
                    lastStatusBanner = "Recovering GATT session..."
                )
                closeActiveGatt()
                recoveryJob?.cancel()
                recoveryJob = scope.launch {
                    delay(500L)
                    if (!manualDisconnectRequested && targetDeviceAddress == addr) {
                        connectInternal(addr, name ?: addr, resetRecoveryCounter = false)
                    }
                }
            }
            BleGattRecoveryPolicy.RecoveryAction.EXHAUSTED -> {
                appendDiagnosticLog(
                    "GATT cache recovery exhausted after ${BleGattRecoveryPolicy.MAX_RECOVERY_ATTEMPTS} attempts ($reason)"
                )
                handleUnexpectedDisconnect("CCCD invalid handle (recovery exhausted)")
            }
        }
    }

    private fun discoverServicesStep(gatt: BluetoothGatt) {
        clearCachedCharacteristicRefs()
        gattQueue.enqueue(
            tag = "discoverServices",
            priority = BleGattOperationQueue.Priority.CONTROL,
            execute = { gatt.discoverServices() },
            onDone = { success ->
                if (!success) {
                    appendDiagnosticLog("discoverServices failed or timed out")
                    if (BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt) && !manualDisconnectRequested) {
                        handleUnexpectedDisconnect("Service discovery failed or timed out")
                    }
                }
            }
        )
    }

    private fun subscribeToCommandNotifications(
        gatt: BluetoothGatt,
        notifyChar: BluetoothGattCharacteristic,
        onSubscribed: () -> Unit
    ) {
        val localSet = gatt.setCharacteristicNotification(notifyChar, true)
        val cccd = notifyChar.getDescriptor(VisteonBleConstants.CCCD_UUID)
        if (!localSet || cccd == null) {
            appendDiagnosticLog("Missing CCCD on command notify characteristic")
            handleUnexpectedDisconnect("CCCD descriptor missing")
            return
        }

        // BlueZ can retain a bonded peer's CCCD. Rewriting the same value succeeds
        // without calling StartNotify, so transition through disabled first.
        writeCommandCccd(gatt, cccd, enable = false) {
            writeCommandCccd(gatt, cccd, enable = true, onWritten = onSubscribed)
        }
    }

    private fun writeCommandCccd(
        gatt: BluetoothGatt,
        cccd: BluetoothGattDescriptor,
        enable: Boolean,
        onWritten: () -> Unit
    ) {
        val value = if (enable) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        gattQueue.enqueue(
            tag = if (enable) "enableCommandCccd" else "disableCommandCccd",
            priority = BleGattOperationQueue.Priority.CONTROL,
            // The initial protected write can start an SMP exchange with a 30-second pairing timer.
            timeoutMs = VisteonBleConstants.GATT_PAIRING_CCCD_TIMEOUT_MS.takeIf {
                !enable && gatt.device.bondState != BluetoothDevice.BOND_BONDED
            },
            execute = {
                lastCccdWriteStatus = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(cccd, value) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = value
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
            },
            onDone = completed@{ success ->
                if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt) || manualDisconnectRequested) {
                    return@completed
                }
                val status = lastCccdWriteStatus
                when {
                    success -> onWritten()
                    status == null -> handleUnexpectedDisconnect("CCCD write failed or timed out")
                    BleGattRecoveryPolicy.isStaleCccdWriteStatus(status) ->
                        attemptGattCacheRecovery(gatt, "CCCD stale/invalid handle status=$status")
                    else -> handleUnexpectedDisconnect("CCCD write failed (status=$status)")
                }
            }
        )
    }

    private fun handleDeviceInfoRead(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int
    ) {
        lastDeviceInfoReadStatus = status
        if (characteristic.uuid == VisteonBleConstants.CHAR_DEVICE_INFO_READ_UUID && status == BluetoothGatt.GATT_SUCCESS) {
            BleProtocolCodec.decodeDeviceInfo(value).onSuccess { info ->
                _uiState.value = _uiState.value.copy(deviceInfo = info)
                appendDiagnosticLog("DeviceInfo: model=${info.model}, fw=${info.firmwareVersion}, caps=${info.capabilities}")
            }.onFailure { err ->
                appendDiagnosticLog("Optional DeviceInfo parse warning: ${err.message}")
            }
        }
        gattQueue.onOperationCompleted(status == BluetoothGatt.GATT_SUCCESS, "readDeviceInfo status=$status")
    }

    private fun isAddressBonded(address: String): Boolean {
        val ctx = appContext ?: return false
        if (!BlePermissionHelper.hasConnectPermission(ctx)) return false
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx) ?: return false
        return try {
            adapter.getRemoteDevice(address.uppercase()).bondState == BluetoothDevice.BOND_BONDED
        } catch (_: Throwable) {
            false
        }
    }

    private fun verifyCommandChannelReady(gatt: BluetoothGatt) {
        if (!BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt) || manualDisconnectRequested) {
            return
        }
        waitingForCommandChannelProbe = true
        _uiState.value = _uiState.value.copy(
            connectionState = BleConnectionState.DISCOVERING,
            lastStatusBanner = "Verifying encrypted command channel..."
        )
        val msgId = nextMessageId.getAndUpdate { if (it >= 0xFFFE) 1 else it + 1 }
        val devInfoBytes = BleProtocolCodec.encodeDeviceInfoEnvelope(
            messageId = msgId,
            payload = BleDeviceInfoPayload(
                model = Build.MODEL ?: "Android",
                protocolVersion = VisteonBleConstants.PROTOCOL_VERSION,
                activeTransport = "ble",
                maxMtu = _uiState.value.negotiatedMtu
            )
        )
        val sent = sendAtomicTelemetryFrame(
            msgId,
            devInfoBytes,
            BleGattOperationQueue.Priority.CONTROL,
            "dev_info_probe",
            allowDuringProbe = true
        )
        if (!sent) {
            waitingForCommandChannelProbe = false
            handleUnexpectedDisconnect("Failed to enqueue encrypted command-channel probe")
            return
        }

        commandChannelVerifyJob?.cancel()
        commandChannelVerifyJob = scope.launch {
            delay(2_500L)
            if (!waitingForCommandChannelProbe || !BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) {
                return@launch
            }
            waitingForCommandChannelProbe = false
            val action = BleGattRecoveryPolicy.resolveCommandChannelVerifyOutcome(
                pingReceived = false,
                verifyAttemptsSoFar = commandChannelVerifyAttempt,
                manualDisconnectRequested = manualDisconnectRequested
            )
            when (action) {
                BleGattRecoveryPolicy.CommandChannelVerifyAction.MARK_READY -> markConnectionReady(gatt)
                BleGattRecoveryPolicy.CommandChannelVerifyAction.RESUBSCRIBE_CCCD -> {
                    commandChannelVerifyAttempt++
                    val notifyChar = commandNotifyChar
                    if (notifyChar != null) {
                        appendDiagnosticLog("Command channel probe timed out; re-subscribing CCCD (attempt #$commandChannelVerifyAttempt)")
                        subscribeToCommandNotifications(gatt, notifyChar) {
                            verifyCommandChannelReady(gatt)
                        }
                    } else {
                        handleUnexpectedDisconnect("Command notify characteristic missing during readiness check")
                    }
                }
                BleGattRecoveryPolicy.CommandChannelVerifyAction.RECONNECT_CLEAN -> {
                    commandChannelVerifyAttempt++
                    val addr = targetDeviceAddress
                    val name = targetDeviceName ?: addr
                    if (addr != null) {
                        appendDiagnosticLog("Command channel still unsubscribed; performing clean bonded reconnect")
                        closeActiveGatt()
                        recoveryJob?.cancel()
                        recoveryJob = scope.launch {
                            delay(500L)
                            if (!manualDisconnectRequested && targetDeviceAddress == addr) {
                                connectInternal(addr, name ?: addr, resetRecoveryCounter = false)
                            }
                        }
                    } else {
                        handleUnexpectedDisconnect("Encrypted command channel verification timed out")
                    }
                }
                BleGattRecoveryPolicy.CommandChannelVerifyAction.FAIL_DISCONNECT -> {
                    handleUnexpectedDisconnect("Encrypted command channel verification timed out")
                }
            }
        }
    }

    private fun markConnectionReady(gatt: BluetoothGatt) {
        val deviceName = targetDeviceName ?: gatt.device?.address ?: "Visteon Dashboard"
        val deviceAddr = gatt.device?.address?.uppercase() ?: targetDeviceAddress
        hasEstablishedSession = true
        gattCacheRecoveryAttempt = 0

        _uiState.value = _uiState.value.copy(
            connectionState = BleConnectionState.READY,
            connectedDeviceAddress = deviceAddr,
            connectedDeviceName = deviceName,
            lastErrorMessage = null,
            lastStatusBanner = "READY: $deviceName (MTU ${_uiState.value.negotiatedMtu})"
        )
        appendDiagnosticLog("BLE session READY ($deviceName)")
        appContext?.let { VisteonBleService.start(it, "BLE: $deviceName") }

        val cb = transportCallbacks
        if (cb != null && BleGattRecoveryPolicy.shouldDispatchTransportReady(readyDispatchedForConnection)) {
            readyDispatchedForConnection = true
            cb.onTransportReady(transportType, deviceName)
        } else {
            // Standalone fallback when not coordinator-managed
            sendTelemetryState(VisteonNavigationBridge.navigationState.value, forceSend = true)
        }
    }

    private fun handleIncomingCommandNotification(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        packet: ByteArray
    ) {
        if (characteristic.uuid != VisteonBleConstants.CHAR_COMMAND_NOTIFY_UUID) return
        incrementCounters { it.copy(rxPackets = it.rxPackets + 1) }

        val sourceAddress = gatt.device?.address?.uppercase()
        val isAuthorized = sourceAddress != null &&
            sourceAddress == targetDeviceAddress &&
            authorizedStore?.isAuthorized(sourceAddress) == true

        when (val assembled = reassembler.onPacketReceived(packet)) {
            is BlePacketReassembler.ReassemblyResult.Pending -> Unit
            is BlePacketReassembler.ReassemblyResult.Rejected -> {
                incrementCounters { it.copy(rxMalformedOrRejected = it.rxMalformedOrRejected + 1) }
                appendDiagnosticLog("Rejected incoming packet: ${assembled.reason}")
            }
            is BlePacketReassembler.ReassemblyResult.Complete -> {
                incrementCounters { it.copy(rxCommands = it.rxCommands + 1) }
                if (waitingForCommandChannelProbe && BleGattRecoveryPolicy.shouldAcceptCallback(gatt, activeGatt)) {
                    waitingForCommandChannelProbe = false
                    commandChannelVerifyJob?.cancel()
                    commandChannelVerifyJob = null
                    appendDiagnosticLog("Encrypted command channel verified via live notification")
                    markConnectionReady(gatt)
                }
                val cb = transportCallbacks
                if (cb != null) {
                    val result = cb.onInboundCommandPayload(
                        transport = transportType,
                        rawJsonPayload = assembled.payload,
                        isAuthorizedSource = isAuthorized,
                        sourceAddress = sourceAddress
                    )
                    if (!result.ok && (result.code == BleStatusCode.UNAUTHORIZED || result.code == BleStatusCode.DUPLICATE_COMMAND)) {
                        incrementCounters { it.copy(duplicateOrUnauthorizedDropped = it.duplicateOrUnauthorizedDropped + 1) }
                    } else if (!result.ok && result.code == BleStatusCode.MALFORMED_REQUEST) {
                        incrementCounters { it.copy(rxMalformedOrRejected = it.rxMalformedOrRejected + 1) }
                    }
                    appendCommandLog("IN ${result.command}#${result.requestId} -> ${result.code}: ${result.message}")
                } else {
                    val result = commandDispatcher.dispatch(assembled.payload, isAuthorized)
                    if (!result.ok && (result.code == BleStatusCode.UNAUTHORIZED || result.code == BleStatusCode.DUPLICATE_COMMAND)) {
                        incrementCounters { it.copy(duplicateOrUnauthorizedDropped = it.duplicateOrUnauthorizedDropped + 1) }
                    } else if (!result.ok && result.code == BleStatusCode.MALFORMED_REQUEST) {
                        incrementCounters { it.copy(rxMalformedOrRejected = it.rxMalformedOrRejected + 1) }
                    }
                    appendCommandLog("IN ${result.command}#${result.requestId} -> ${result.code}: ${result.message}")
                    sendCommandResult(gatt, result)
                }
            }
        }
    }

    private fun sendCommandResult(gatt: BluetoothGatt, result: BleCommandResultPayload) {
        val resultChar = commandResultWriteChar ?: return
        val msgId = nextMessageId.getAndUpdate { if (it >= 0xFFFE) 1 else it + 1 }
        val payload = try {
            BleProtocolCodec.encodeCommandResultEnvelope(msgId, result)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            appendDiagnosticLog("Failed encoding cmd_res: ${e.message}")
            return
        }

        val packets = BlePacketFramer.fragment(msgId, payload, _uiState.value.attPayloadSize)
        val writeType = resolveWriteType(resultChar)
        packets.forEachIndexed { idx, pkt ->
            gattQueue.enqueue(
                tag = "cmd_res#${result.requestId}[${idx + 1}/${packets.size}]",
                priority = BleGattOperationQueue.Priority.CONTROL,
                execute = { writeCharacteristicCompat(gatt, resultChar, pkt, writeType) },
                onDone = { success ->
                    if (success) {
                        incrementCounters { it.copy(txPackets = it.txPackets + 1) }
                    } else {
                        incrementCounters { it.copy(txErrors = it.txErrors + 1) }
                    }
                }
            )
        }
    }

    private fun handleUnexpectedDisconnect(reason: String) {
        closeActiveGatt()
        reassembler.reset()

        val addr = targetDeviceAddress
        val name = targetDeviceName ?: addr
        if (!hasEstablishedSession) {
            targetDeviceAddress = null
            targetDeviceName = null
            appContext?.let { VisteonBleService.stop(it) }
            _uiState.value = _uiState.value.copy(
                connectionState = BleConnectionState.DISCONNECTED,
                connectedDeviceAddress = null,
                connectedDeviceName = null,
                deviceInfo = null,
                lastErrorMessage = "Could not connect to ${name ?: "device"}. Make sure dashboard is powered on and nearby.",
                lastAttemptedAddress = addr,
                lastAttemptedName = name,
                lastStatusBanner = "Connection failed ($reason)"
            )
            transportCallbacks?.onTransportDisconnected(transportType, reason)
            appendDiagnosticLog("Initial BLE connect failed ($reason); skipped auto-reconnect")
            return
        }

        val isBonded = addr != null && isAddressBonded(addr)
        if (!BleGattRecoveryPolicy.shouldAutoReconnect(manualDisconnectRequested, isBonded) ||
            addr == null ||
            reconnectAttempt >= VisteonBleConstants.MAX_RECONNECT_ATTEMPTS
        ) {
            hasEstablishedSession = false
            targetDeviceAddress = null
            targetDeviceName = null
            appContext?.let { VisteonBleService.stop(it) }
            _uiState.value = _uiState.value.copy(
                connectionState = BleConnectionState.DISCONNECTED,
                connectedDeviceAddress = null,
                connectedDeviceName = null,
                deviceInfo = null,
                lastErrorMessage = if (!manualDisconnectRequested && addr != null) {
                    "Lost connection to ${name ?: "device"}"
                } else {
                    null
                },
                lastAttemptedAddress = addr,
                lastAttemptedName = name,
                lastStatusBanner = "Disconnected ($reason)"
            )
            transportCallbacks?.onTransportDisconnected(transportType, reason)
            appendDiagnosticLog("Auto-reconnect exhausted or skipped: $reason")
            return
        }

        reconnectAttempt++
        val delayMs = VisteonBleConstants.RECONNECT_BASE_DELAY_MS * (1L shl (reconnectAttempt - 1))
        incrementCounters { it.copy(reconnectCount = it.reconnectCount + 1) }
        _uiState.value = _uiState.value.copy(
            connectionState = BleConnectionState.RECONNECTING,
            lastStatusBanner = "Reconnecting ($reconnectAttempt/${VisteonBleConstants.MAX_RECONNECT_ATTEMPTS}) in ${delayMs / 1000}s..."
        )
        appendDiagnosticLog("Scheduling reconnect #$reconnectAttempt in ${delayMs}ms ($reason)")

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!manualDisconnectRequested && targetDeviceAddress == addr) {
                connectInternal(addr, name ?: addr)
            }
        }
    }

    private fun resolveWriteType(characteristic: BluetoothGattCharacteristic): Int {
        return if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
    }

    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
        writeType: Int
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, data, writeType) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            characteristic.value = data
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun updateStatus(banner: String) {
        _uiState.value = _uiState.value.copy(lastStatusBanner = banner)
    }

    private inline fun incrementCounters(transform: (BleCounters) -> BleCounters) {
        val next = transform(_uiState.value.counters).copy(
            queueDepth = gattQueue.pendingCount(),
            droppedOrShedOperations = gattQueue.droppedCount()
        )
        _uiState.value = _uiState.value.copy(counters = next)
    }

    private fun appendCommandLog(entry: String) {
        val line = "${logTimeFormat.format(Date())} $entry"
        val updated = (_uiState.value.commandLogs + line)
            .takeLast(VisteonBleConstants.MAX_DIAGNOSTIC_LOG_ENTRIES)
        _uiState.value = _uiState.value.copy(commandLogs = updated)
    }

    private fun appendDiagnosticLog(entry: String) {
        val line = "${logTimeFormat.format(Date())} $entry"
        Timber.d("[VisteonBle] %s", entry)
        val updated = (_uiState.value.diagnosticLogs + line)
            .takeLast(VisteonBleConstants.MAX_DIAGNOSTIC_LOG_ENTRIES)
        _uiState.value = _uiState.value.copy(diagnosticLogs = updated)
        transportCallbacks?.onDiagnosticEvent("BLE", entry)
    }
}
