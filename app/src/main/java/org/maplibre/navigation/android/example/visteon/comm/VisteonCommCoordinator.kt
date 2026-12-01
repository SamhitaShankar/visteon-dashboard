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
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.visteon.ble.AuthorizedDeviceStore
import org.maplibre.navigation.android.example.visteon.ble.BleCommandDispatcher
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleCommandResultPayload
import org.maplibre.navigation.android.example.visteon.ble.BleDualMtuVerificationReport
import org.maplibre.navigation.android.example.visteon.ble.BlePacketFramer
import org.maplibre.navigation.android.example.visteon.ble.BlePacketReassembler
import org.maplibre.navigation.android.example.visteon.ble.BlePermissionHelper
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolVerificationRunner
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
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
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    val classicState: BluetoothClassicUiState = BluetoothClassicUiState(),
    val bleState: VisteonBleUiState = VisteonBleUiState(),
    val commandLogs: List<String> = emptyList(),
    val diagnosticLogs: List<String> = emptyList()
)

/**
 * Unified Dashboard communication coordinator managing:
 * - Single active physical transport (Bluetooth Classic RFCOMM primary, BLE GATT alternative).
 * - Single subscription to [VisteonNavigationBridge.navigationState].
 * - Single extensible [BleCommandDispatcher] and navigation control integration.
 * - Coalesced latest-state telemetry + initial snapshot on readiness.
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
    private var bleSubJob: Job? = null
    private var classicSubJob: Job? = null
    private var coalesceJob: Job? = null

    @Volatile
    private var lastSentSignature: String? = null

    @Volatile
    private var lastSentTransitionKey: String? = null

    @Volatile
    private var lastSentTimeMs: Long = 0L

    @Volatile
    private var pendingState: VisteonNavigationState? = null

    private val commandDispatcher = BleCommandDispatcher(object : NavigationCommandHandler {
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
    })

    fun init(context: Context) {
        val app = context.applicationContext
        this.appContext = app
        if (authorizedStore == null) {
            authorizedStore = SharedPreferencesAuthorizedDeviceStore(app)
        }

        BluetoothClassicManager.init(app, this)
        VisteonBleManager.initWithCoordinator(app, this)
        refreshEnvironmentStatus()

        if (initialized.compareAndSet(false, true)) {
            observeTransports()
            observeNavigationTelemetry()
            appendDiagnosticLog("SYSTEM", "VisteonCommCoordinator initialized (default=Bluetooth Classic RFCOMM)")
        }
    }

    fun selectTransport(transport: VisteonTransportType) {
        val current = _uiState.value.selectedTransport
        if (current == transport) return

        // Enforce single active physical transport at a time
        when (current) {
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM -> BluetoothClassicManager.disconnect(manual = true)
            VisteonTransportType.BLE_GATT -> VisteonBleManager.disconnect(manual = true)
        }

        coalesceJob?.cancel()
        pendingState = null
        lastSentSignature = null
        lastSentTransitionKey = null
        commandDispatcher.resetSession()

        _uiState.value = _uiState.value.copy(selectedTransport = transport)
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
            coalesceJob?.cancel()
            pendingState = null
            lastSentSignature = null
        }
        refreshEnvironmentStatus()
    }

    fun setLiveTelemetryInspectionEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(liveTelemetryInspectionEnabled = enabled)
        VisteonBleManager.setLiveTelemetryInspectionEnabled(enabled)
        if (enabled) {
            updateLocalTelemetryPreview(VisteonNavigationBridge.navigationState.value)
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
        when (_uiState.value.selectedTransport) {
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM -> BluetoothClassicManager.disconnect(manual = true)
            VisteonTransportType.BLE_GATT -> VisteonBleManager.disconnect(manual = true)
        }
    }

    // ---- Debug Loopback Tests (Never mark physical state READY/CONNECTED) ----
    fun runClassicLoopbackCommand(commandName: String = BleCommandName.PING) {
        if (!BuildConfig.DEBUG) return

        val state = VisteonNavigationBridge.navigationState.value
        val msgId = nextId()
        val report = RfcommProtocolVerificationRunner.runSelfTest(state, msgId)
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(
            msgId, state, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        )

        val reqId = nextId()
        val cmdBytes = BleProtocolCodec.encodeCommandEnvelope(
            reqId, commandName, maxMessageBytes = VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        )
        val cmdFrame = RfcommFrameCodec.encodeFrame(cmdBytes)
        val decoder = RfcommFrameDecoder()
        val decodedCmd = decoder.feed(cmdFrame).frames.firstOrNull()

        val result = decodedCmd?.let {
            commandDispatcher.dispatch(it, isAuthorizedSource = true)
        } ?: BleCommandResultPayload(
            requestId = reqId,
            command = commandName,
            ok = false,
            code = BleStatusCode.MALFORMED_REQUEST,
            message = "RFCOMM loopback decode error"
        )

        val resId = nextId()
        val resBytes = BleProtocolCodec.encodeCommandResultEnvelope(
            resId, result, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        )
        val resFrame = RfcommFrameCodec.encodeFrame(resBytes)

        val latestJson = BleProtocolCodec.encodeNavStateEnvelope(
            msgId, VisteonNavigationBridge.navigationState.value, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        )

        val summary = "[RFCOMM SIMULATED LOOPBACK] cmd=$commandName#$reqId -> ${result.code} (${result.message}) | ack=${resFrame.size}B"
        BluetoothClassicManager.updateLoopbackUi(summary, report)

        _uiState.value = _uiState.value.copy(
            latestOutgoingTelemetryJson = latestJson.decodeToString(),
            latestOutgoingPayloadBytes = latestJson.size
        )
        onCommandLog("RFCOMM-LOOP", "IN $commandName#$reqId -> OUT ${result.code}: ${result.message}")
        appendDiagnosticLog("RFCOMM-LOOP", summary)
    }

    fun runClassicVerificationSuite(): RfcommVerificationReport? {
        if (!BuildConfig.DEBUG) return null
        val state = VisteonNavigationBridge.navigationState.value
        val msgId = nextId()
        val report = RfcommProtocolVerificationRunner.runSelfTest(state, msgId)
        val navBytes = BleProtocolCodec.encodeNavStateEnvelope(
            msgId, state, VisteonClassicConstants.MAX_FRAME_PAYLOAD_BYTES
        )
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

    // ---- Transport Callbacks ----
    override fun onTransportReady(transport: VisteonTransportType, deviceName: String) {
        if (transport != _uiState.value.selectedTransport) {
            Timber.w("Ignoring onTransportReady from inactive transport %s", transport)
            return
        }
        commandDispatcher.resetSession()
        lastSentSignature = null
        lastSentTransitionKey = null
        appendDiagnosticLog(transport.name, "Session READY: $deviceName (pushing initial snapshot)")
        val instance = activePhysicalTransport() ?: return
        pushTelemetryToTransport(instance, VisteonNavigationBridge.navigationState.value, forceSend = true)
    }

    override fun onTransportDisconnected(transport: VisteonTransportType, reason: String) {
        if (transport == _uiState.value.selectedTransport) {
            commandDispatcher.resetSession()
            lastSentSignature = null
            lastSentTransitionKey = null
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
