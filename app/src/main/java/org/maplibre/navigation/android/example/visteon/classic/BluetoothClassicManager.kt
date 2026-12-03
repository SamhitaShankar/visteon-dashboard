package org.maplibre.navigation.android.example.visteon.classic

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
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
import org.maplibre.navigation.android.example.visteon.ble.AuthorizedDeviceStore
import org.maplibre.navigation.android.example.visteon.ble.BlePermissionHelper
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import org.maplibre.navigation.android.example.visteon.ble.SharedPreferencesAuthorizedDeviceStore
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleService
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonDashboardTransport
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportCallbacks
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import timber.log.Timber
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Primary Android Bluetooth Classic RFCOMM Client targeting Raspberry Pi 4 (BlueZ) servers.
 * - Uses strict secure RFCOMM sockets ([BluetoothDevice.createRfcommSocketToServiceRecord]).
 * - Never falls back silently to insecure RFCOMM.
 * - Keeps discovery cancellation, pairing, blocking connect(), and full-duplex streams off main thread.
 */
@SuppressLint("MissingPermission")
object BluetoothClassicManager : VisteonDashboardTransport {

    override val transportType: VisteonTransportType = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM

    private val _uiState = MutableStateFlow(BluetoothClassicUiState())
    val uiState: StateFlow<BluetoothClassicUiState> = _uiState.asStateFlow()

    override val isReady: Boolean
        get() = _uiState.value.connectionState == DashboardConnectionState.READY

    override fun maxArtworkRawChunkBytes(): Int {
        return org.maplibre.navigation.android.example.visteon.media.VisteonArtworkProcessor.RFCOMM_RAW_CHUNK_BYTES
    }

    override fun maxRouteRawChunkBytes(): Int {
        return org.maplibre.navigation.android.example.visteon.route.VisteonRouteProcessor.RFCOMM_RAW_ROUTE_CHUNK_BYTES
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisteonRfcommWriter").apply { isDaemon = true }
    }

    private val initialized = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var callbacks: VisteonTransportCallbacks? = null

    private var authorizedStore: AuthorizedDeviceStore? = null

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var activeInput: InputStream? = null

    @Volatile
    private var activeOutput: OutputStream? = null

    private var connectJob: Job? = null
    private var readerJob: Job? = null
    private var reconnectJob: Job? = null

    @Volatile
    private var targetDeviceAddress: String? = null

    @Volatile
    private var targetDeviceName: String? = null

    @Volatile
    private var pendingConnectAfterBondAddress: String? = null

    @Volatile
    private var manualDisconnectRequested: Boolean = false

    @Volatile
    private var reconnectAttempt: Int = 0

    @Volatile
    private var hasEstablishedSession: Boolean = false

    private val discoveredMap = LinkedHashMap<String, ClassicBluetoothDevice>()
    private val frameDecoder = RfcommFrameDecoder()
    private val writeQueue = RfcommWriteQueue()
    private val writerDrainScheduled = AtomicBoolean(false)

    private val discoveryAndBondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> {
                    _uiState.value = _uiState.value.copy(
                        isDiscovering = true,
                        connectionState = if (_uiState.value.connectionState == DashboardConnectionState.DISCONNECTED) {
                            DashboardConnectionState.DISCOVERING
                        } else {
                            _uiState.value.connectionState
                        },
                        lastStatusBanner = "Discovering Classic Bluetooth devices..."
                    )
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    _uiState.value = _uiState.value.copy(
                        isDiscovering = false,
                        connectionState = if (_uiState.value.connectionState == DashboardConnectionState.DISCOVERING) {
                            DashboardConnectionState.DISCONNECTED
                        } else {
                            _uiState.value.connectionState
                        },
                        lastStatusBanner = "Classic discovery finished (${discoveredMap.size} found)"
                    )
                }

                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? = getDeviceExtra(intent)
                    val addr = device?.address?.uppercase() ?: return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                    val name = try {
                        device.name ?: addr
                    } catch (_: SecurityException) {
                        addr
                    }
                    val bonded = try {
                        device.bondState == BluetoothDevice.BOND_BONDED
                    } catch (_: SecurityException) {
                        false
                    }
                    val bonding = try {
                        device.bondState == BluetoothDevice.BOND_BONDING
                    } catch (_: SecurityException) {
                        false
                    }
                    val entry = ClassicBluetoothDevice(
                        address = addr,
                        name = name,
                        rssi = if (rssi == Short.MIN_VALUE.toInt()) null else rssi,
                        isBonded = bonded,
                        isBonding = bonding,
                        isAuthorized = authorizedStore?.isAuthorized(addr) == true
                    )
                    synchronized(discoveredMap) {
                        discoveredMap[addr] = entry
                        _uiState.value = _uiState.value.copy(
                            discoveredDevices = discoveredMap.values.sortedByDescending { it.isAuthorized }
                        )
                    }
                }

                BluetoothDevice.ACTION_NAME_CHANGED -> {
                    val device: BluetoothDevice? = getDeviceExtra(intent)
                    val addr = device?.address?.uppercase() ?: return
                    val resolvedName = try {
                        device.name ?: addr
                    } catch (_: SecurityException) {
                        addr
                    }
                    synchronized(discoveredMap) {
                        discoveredMap[addr]?.let { existing ->
                            if (existing.name != resolvedName) {
                                discoveredMap[addr] = existing.copy(name = resolvedName)
                                _uiState.value = _uiState.value.copy(
                                    discoveredDevices = discoveredMap.values.sortedByDescending { it.isAuthorized }
                                )
                            }
                        }
                    }
                    refreshPairedDevices()
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device: BluetoothDevice? = getDeviceExtra(intent)
                    val addr = device?.address?.uppercase() ?: return
                    val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                    val prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                    refreshPairedDevices()
                    refreshDiscoveredBondFlags(addr, bondState)

                    val pendingAddr = pendingConnectAfterBondAddress
                    if (pendingAddr == addr) {
                        when (bondState) {
                            BluetoothDevice.BOND_BONDED -> {
                                pendingConnectAfterBondAddress = null
                                logEvent("Pairing completed for $addr; starting secure RFCOMM connect")
                                connectSocketInternal(device, targetDeviceName ?: addr)
                            }
                            BluetoothDevice.BOND_NONE -> if (prevState == BluetoothDevice.BOND_BONDING) {
                                pendingConnectAfterBondAddress = null
                                _uiState.value = _uiState.value.copy(
                                    connectionState = DashboardConnectionState.ERROR,
                                    lastStatusBanner = "Pairing declined/failed for $addr (insecure RFCOMM disabled)"
                                )
                                logEvent("Bond failed for $addr; insecure RFCOMM fallback prohibited")
                            }
                        }
                    }
                }
            }
        }
    }

    override fun init(context: Context, callbacks: VisteonTransportCallbacks) {
        val app = context.applicationContext
        this.appContext = app
        this.callbacks = callbacks
        if (authorizedStore == null) {
            authorizedStore = SharedPreferencesAuthorizedDeviceStore(app)
        }
        registerDiscoveryReceiverIfNeeded(app)
        refreshEnvironmentStatus()
        if (initialized.compareAndSet(false, true)) {
            logEvent("BluetoothClassicManager initialized (RFCOMM secure client ready)")
        }
    }

    override fun refreshEnvironmentStatus() {
        refreshPairedDevices()
        val selectedAddr = targetDeviceAddress
        if (selectedAddr != null) {
            val ctx = appContext
            val adapter = ctx?.let { BlePermissionHelper.getBluetoothAdapter(it) }
            val bonded = if (ctx != null && adapter != null && BlePermissionHelper.hasConnectPermission(ctx)) {
                try {
                    adapter.getRemoteDevice(selectedAddr).bondState == BluetoothDevice.BOND_BONDED
                } catch (_: Exception) {
                    false
                }
            } else false
            _uiState.value = _uiState.value.copy(
                selectedDeviceBonded = bonded,
                selectedDeviceAuthorized = authorizedStore?.isAuthorized(selectedAddr) == true
            )
        }
    }

    fun startDiscovery(): Boolean {
        val ctx = appContext ?: return false
        if (!BlePermissionHelper.hasScanPermission(ctx) || !BlePermissionHelper.hasConnectPermission(ctx)) {
            updateBanner("Missing Bluetooth scan/connect permissions")
            return false
        }
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
        if (adapter == null || !BlePermissionHelper.isBluetoothEnabled(ctx)) {
            updateBanner("Bluetooth adapter unavailable or disabled")
            return false
        }

        discoveredMap.clear()
        _uiState.value = _uiState.value.copy(discoveredDevices = emptyList())
        refreshPairedDevices()
        return try {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
            val started = adapter.startDiscovery()
            if (!started) {
                updateBanner("Failed to start Classic Bluetooth discovery")
            } else {
                logEvent("Started Classic Bluetooth discovery")
            }
            started
        } catch (se: SecurityException) {
            updateBanner("Discovery permission denied: ${se.message}")
            false
        }
    }

    fun stopDiscovery() {
        val ctx = appContext ?: return
        if (!BlePermissionHelper.hasScanPermission(ctx)) return
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx) ?: return
        try {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
        } catch (_: Exception) {
        }
        if (_uiState.value.isDiscovering) {
            _uiState.value = _uiState.value.copy(
                isDiscovering = false,
                connectionState = if (_uiState.value.connectionState == DashboardConnectionState.DISCOVERING) {
                    DashboardConnectionState.DISCONNECTED
                } else {
                    _uiState.value.connectionState
                }
            )
        }
    }

    fun authorizeAndConnect(address: String, deviceName: String?) {
        val ctx = appContext ?: return
        if (!BlePermissionHelper.hasConnectPermission(ctx)) {
            updateBanner("Missing BLUETOOTH_CONNECT permission")
            return
        }
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
        if (adapter == null || !BlePermissionHelper.isBluetoothEnabled(ctx)) {
            updateBanner("Enable Bluetooth before connecting RFCOMM")
            return
        }

        stopDiscovery()
        manualDisconnectRequested = false
        hasEstablishedSession = false
        reconnectAttempt = 0
        reconnectJob?.cancel()

        val normalized = address.uppercase()
        val display = deviceName?.ifBlank { normalized } ?: normalized
        authorizedStore?.authorizeDevice(normalized, display)
        targetDeviceAddress = normalized
        targetDeviceName = display
        _uiState.value = _uiState.value.copy(
            lastErrorMessage = null,
            lastAttemptedAddress = normalized,
            lastAttemptedName = display
        )
        refreshPairedDevices()
        refreshDiscoveredAuthorizationFlags()

        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(normalized)
        } catch (e: IllegalArgumentException) {
            updateBanner("Invalid Bluetooth address: $normalized")
            return
        }

        when (device.bondState) {
            BluetoothDevice.BOND_BONDED -> {
                _uiState.value = _uiState.value.copy(
                    selectedDeviceAddress = normalized,
                    selectedDeviceName = display,
                    selectedDeviceBonded = true,
                    selectedDeviceAuthorized = true
                )
                connectSocketInternal(device, display)
            }

            BluetoothDevice.BOND_BONDING -> {
                pendingConnectAfterBondAddress = normalized
                _uiState.value = _uiState.value.copy(
                    connectionState = DashboardConnectionState.PAIRING,
                    selectedDeviceAddress = normalized,
                    selectedDeviceName = display,
                    selectedDeviceBonded = false,
                    selectedDeviceAuthorized = true,
                    lastStatusBanner = "Pairing in progress with $display..."
                )
            }

            else -> {
                pendingConnectAfterBondAddress = normalized
                _uiState.value = _uiState.value.copy(
                    connectionState = DashboardConnectionState.PAIRING,
                    selectedDeviceAddress = normalized,
                    selectedDeviceName = display,
                    selectedDeviceBonded = false,
                    selectedDeviceAuthorized = true,
                    lastStatusBanner = "Initiating pairing with $display..."
                )
                logEvent("Device $normalized not bonded; initiating createBond() before secure RFCOMM")
                if (!device.createBond()) {
                    pendingConnectAfterBondAddress = null
                    _uiState.value = _uiState.value.copy(
                        connectionState = DashboardConnectionState.ERROR,
                        lastStatusBanner = "Failed to initiate pairing with $display"
                    )
                    logEvent("createBond() returned false for $normalized")
                }
            }
        }
    }

    fun revokeAuthorization(address: String) {
        val normalized = address.uppercase()
        authorizedStore?.revokeDevice(normalized)
        if (targetDeviceAddress == normalized) {
            disconnect(manual = true)
        }
        refreshPairedDevices()
        refreshDiscoveredAuthorizationFlags()
        logEvent("Revoked Classic authorization for $normalized")
    }

    override fun disconnect(manual: Boolean) {
        manualDisconnectRequested = manual
        hasEstablishedSession = false
        pendingConnectAfterBondAddress = null
        reconnectJob?.cancel()
        reconnectJob = null
        stopDiscovery()
        closeSocketAndStreams()

        targetDeviceAddress = null
        targetDeviceName = null
        frameDecoder.reset()

        appContext?.let { VisteonBleService.stop(it) }

        _uiState.value = _uiState.value.copy(
            connectionState = DashboardConnectionState.DISCONNECTED,
            selectedDeviceAddress = null,
            selectedDeviceName = null,
            selectedDeviceBonded = false,
            selectedDeviceAuthorized = false,
            lastErrorMessage = if (manual) null else _uiState.value.lastErrorMessage,
            counters = _uiState.value.counters.copy(queueDepth = 0),
            lastStatusBanner = if (manual) "Classic RFCOMM disconnected manually" else "Classic RFCOMM disconnected"
        )
        callbacks?.onTransportDisconnected(transportType, if (manual) "Manual disconnect" else "Disconnected")
        logEvent(if (manual) "Manual RFCOMM disconnect completed" else "RFCOMM disconnected")
    }

    override fun onBluetoothAdapterStateChanged(state: Int) {
        when (state) {
            BluetoothAdapter.STATE_TURNING_OFF,
            BluetoothAdapter.STATE_OFF -> {
                manualDisconnectRequested = true
                hasEstablishedSession = false
                pendingConnectAfterBondAddress = null
                reconnectJob?.cancel()
                reconnectJob = null
                stopDiscovery()
                closeSocketAndStreams()
                discoveredMap.clear()
                targetDeviceAddress = null
                targetDeviceName = null
                frameDecoder.reset()
                appContext?.let { VisteonBleService.stop(it) }
                _uiState.value = _uiState.value.copy(
                    connectionState = DashboardConnectionState.DISCONNECTED,
                    isDiscovering = false,
                    pairedDevices = emptyList(),
                    discoveredDevices = emptyList(),
                    selectedDeviceAddress = null,
                    selectedDeviceName = null,
                    selectedDeviceBonded = false,
                    selectedDeviceAuthorized = false,
                    lastErrorMessage = null,
                    counters = _uiState.value.counters.copy(queueDepth = 0),
                    lastStatusBanner = "Bluetooth turned OFF (RFCOMM stopped safely)"
                )
            }

            BluetoothAdapter.STATE_ON -> {
                refreshEnvironmentStatus()
            }
        }
    }

    override fun sendTelemetryFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        if (!isReady) return false
        val framed = try {
            RfcommFrameCodec.encodeFrame(jsonBytes)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            logEvent("RFCOMM frame encode error: ${e.message}")
            return false
        }

        val rawPrefix = jsonBytes.decodeToString(0, minOf(64, jsonBytes.size))
        val coalesceKey = if (rawPrefix.contains("\"veh_state\"")) "veh_state" else "nav_state"
        val queued = writeQueue.enqueue(
            id = messageId,
            priority = RfcommWriteQueue.Priority.TELEMETRY,
            frameBytes = framed,
            coalesceKey = coalesceKey
        )
        updateQueueStats()
        if (!queued) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            logEvent("RFCOMM write queue full; dropped telemetry#$messageId")
            return false
        }
        scheduleWriterDrain()
        return true
    }

    override fun sendCommandResultFrame(messageId: Int, resultJsonBytes: ByteArray, requestId: Int): Boolean {
        if (!isReady) return false
        val framed = try {
            RfcommFrameCodec.encodeFrame(resultJsonBytes)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            logEvent("RFCOMM cmd_res encode error: ${e.message}")
            return false
        }

        val queued = writeQueue.enqueue(
            id = requestId,
            priority = RfcommWriteQueue.Priority.CONTROL,
            frameBytes = framed
        )
        updateQueueStats()
        if (!queued) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            logEvent("RFCOMM write queue saturated; failed cmd_res#$requestId")
            return false
        }
        scheduleWriterDrain()
        return true
    }

    override fun sendDeviceInfoFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        return enqueueFrameWithPriority(messageId, jsonBytes, RfcommWriteQueue.Priority.CONTROL, "dev_info")
    }

    override fun sendMediaStateFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        return enqueueFrameWithPriority(messageId, jsonBytes, RfcommWriteQueue.Priority.MEDIA, "media")
    }

    override fun sendNotificationFrame(messageId: Int, jsonBytes: ByteArray): Boolean {
        return enqueueFrameWithPriority(messageId, jsonBytes, RfcommWriteQueue.Priority.NOTIFICATION, "notif")
    }

    private fun enqueueFrameWithPriority(
        messageId: Int,
        jsonBytes: ByteArray,
        priority: RfcommWriteQueue.Priority,
        tag: String
    ): Boolean {
        if (!isReady) return false
        val framed = try {
            RfcommFrameCodec.encodeFrame(jsonBytes)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            logEvent("RFCOMM $tag frame encode error: ${e.message}")
            return false
        }
        val queued = writeQueue.enqueue(
            id = messageId,
            priority = priority,
            frameBytes = framed
        )
        updateQueueStats()
        if (!queued) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            return false
        }
        scheduleWriterDrain()
        return true
    }

    override fun sendArtworkFrame(messageId: Int, jsonBytes: ByteArray, onComplete: (Boolean) -> Unit): Boolean {
        return sendPriorityCallbackFrame(
            tag = "artwork",
            priority = RfcommWriteQueue.Priority.ARTWORK,
            messageId = messageId,
            jsonBytes = jsonBytes,
            onComplete = onComplete
        )
    }

    override fun sendRouteFrame(messageId: Int, jsonBytes: ByteArray, onComplete: (Boolean) -> Unit): Boolean {
        return sendPriorityCallbackFrame(
            tag = "route",
            priority = RfcommWriteQueue.Priority.ROUTE,
            messageId = messageId,
            jsonBytes = jsonBytes,
            onComplete = onComplete
        )
    }

    private fun sendPriorityCallbackFrame(
        tag: String,
        priority: RfcommWriteQueue.Priority,
        messageId: Int,
        jsonBytes: ByteArray,
        onComplete: (Boolean) -> Unit
    ): Boolean {
        if (!isReady) {
            onComplete(false)
            return false
        }
        val framed = try {
            RfcommFrameCodec.encodeFrame(jsonBytes)
        } catch (e: Exception) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            logEvent("RFCOMM $tag frame encode error: ${e.message}")
            onComplete(false)
            return false
        }
        val queued = writeQueue.enqueue(
            id = messageId,
            priority = priority,
            frameBytes = framed,
            onComplete = onComplete
        )
        updateQueueStats()
        if (!queued) {
            incrementCounters { it.copy(txErrors = it.txErrors + 1) }
            onComplete(false)
            return false
        }
        scheduleWriterDrain()
        return true
    }

    fun updateLoopbackUi(summary: String, report: RfcommVerificationReport?) {
        incrementCounters { it.copy(loopbackRuns = it.loopbackRuns + 1) }
        _uiState.value = _uiState.value.copy(
            loopbackLastSummary = summary,
            verificationReport = report ?: _uiState.value.verificationReport
        )
    }

    override fun release() {
        disconnect(manual = true)
        val ctx = appContext
        if (ctx != null && receiverRegistered.compareAndSet(true, false)) {
            try {
                ctx.unregisterReceiver(discoveryAndBondReceiver)
            } catch (_: Exception) {
            }
        }
        initialized.set(false)
    }

    private fun connectSocketInternal(device: BluetoothDevice, displayName: String) {
        val ctx = appContext ?: return
        closeSocketAndStreams()
        frameDecoder.reset()

        val address = device.address.uppercase()
        _uiState.value = _uiState.value.copy(
            connectionState = DashboardConnectionState.CONNECTING,
            selectedDeviceAddress = address,
            selectedDeviceName = displayName,
            lastStatusBanner = "Connecting secure RFCOMM to $displayName..."
        )
        logEvent("Opening secure RFCOMM socket -> $displayName ($address)")

        connectJob = ioScope.launch {
            try {
                val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
                if (adapter != null && BlePermissionHelper.hasScanPermission(ctx) && adapter.isDiscovering) {
                    adapter.cancelDiscovery()
                }

                // Strictly use secure authenticated/encrypted RFCOMM (no insecure fallback)
                val socket = device.createRfcommSocketToServiceRecord(VisteonClassicConstants.RFCOMM_SERVICE_UUID)
                activeSocket = socket
                socket.connect()

                if (!isActive || manualDisconnectRequested) {
                    closeQuietly(socket)
                    return@launch
                }

                activeInput = socket.inputStream
                activeOutput = socket.outputStream
                reconnectAttempt = 0
                hasEstablishedSession = true

                _uiState.value = _uiState.value.copy(
                    connectionState = DashboardConnectionState.READY,
                    lastErrorMessage = null,
                    lastStatusBanner = "RFCOMM READY: $displayName"
                )
                VisteonBleService.start(ctx, "RFCOMM: $displayName")
                logEvent("RFCOMM connected READY ($displayName)")

                startReaderLoop(socket, socket.inputStream, address)
                callbacks?.onTransportReady(transportType, displayName)
            } catch (e: IOException) {
                closeSocketAndStreams()
                if (!manualDisconnectRequested) {
                    handleUnexpectedDisconnect("RFCOMM connect failed: ${e.message ?: "IOException"}")
                }
            } catch (se: SecurityException) {
                closeSocketAndStreams()
                _uiState.value = _uiState.value.copy(
                    connectionState = DashboardConnectionState.ERROR,
                    lastStatusBanner = "RFCOMM permission rejected: ${se.message}"
                )
                logEvent("RFCOMM SecurityException: ${se.message}")
            }
        }
    }

    private fun startReaderLoop(socket: BluetoothSocket, input: InputStream, peerAddress: String) {
        readerJob?.cancel()
        readerJob = ioScope.launch {
            val readBuf = ByteArray(VisteonClassicConstants.READ_BUFFER_BYTES)
            try {
                while (isActive && activeSocket === socket) {
                    val bytesRead = input.read(readBuf)
                    if (bytesRead < 0) {
                        throw IOException("RFCOMM EOF reached")
                    }
                    if (bytesRead == 0) continue

                    incrementCounters { it.copy(rxBytes = it.rxBytes + bytesRead) }
                    val decoded = frameDecoder.feed(readBuf, bytesRead)

                    decoded.errors.forEach { err ->
                        incrementCounters { it.copy(malformedFrames = it.malformedFrames + 1, rxErrors = it.rxErrors + 1) }
                        logEvent("RFCOMM framing error: $err")
                    }

                    decoded.frames.forEach { payload ->
                        handleDecodedFrame(payload, peerAddress)
                    }

                    if (decoded.fatalStreamError) {
                        throw IOException("Fatal RFCOMM frame length corruption")
                    }
                }
            } catch (e: IOException) {
                if (frameDecoder.hasIncompleteFrame()) {
                    logEvent("Discarded incomplete RFCOMM frame (${frameDecoder.bufferedByteCount()} B) on disconnect")
                    frameDecoder.reset()
                }
                if (!manualDisconnectRequested && activeSocket === socket) {
                    closeSocketAndStreams()
                    handleUnexpectedDisconnect(e.message ?: "RFCOMM stream closed")
                }
            }
        }
    }

    private fun handleDecodedFrame(payload: ByteArray, peerAddress: String) {
        val cb = callbacks ?: return
        incrementCounters { it.copy(rxMessages = it.rxMessages + 1) }

        val isAuthorized = peerAddress == targetDeviceAddress &&
            authorizedStore?.isAuthorized(peerAddress) == true

        val res = cb.onInboundCommandPayload(
            transport = transportType,
            rawJsonPayload = payload,
            isAuthorizedSource = isAuthorized,
            sourceAddress = peerAddress
        )
        if (!res.ok && (res.code == BleStatusCode.UNAUTHORIZED || res.code == BleStatusCode.DUPLICATE_COMMAND)) {
            incrementCounters { it.copy(unauthorizedOrDupDropped = it.unauthorizedOrDupDropped + 1) }
        } else if (!res.ok && res.code == BleStatusCode.MALFORMED_REQUEST) {
            incrementCounters { it.copy(malformedFrames = it.malformedFrames + 1) }
        }
    }

    private fun scheduleWriterDrain() {
        if (!writerDrainScheduled.compareAndSet(false, true)) return
        writerExecutor.execute {
            try {
                while (true) {
                    val item = writeQueue.takeNextToWrite() ?: break
                    val output = activeOutput
                    if (output == null || !isReady) {
                        writeQueue.finishInFlight(false)
                        break
                    }
                    try {
                        // Complete atomic frame write before releasing in-flight slot
                        output.write(item.frameBytes)
                        output.flush()
                        writeQueue.finishInFlight(true)
                        incrementCounters {
                            it.copy(
                                txMessages = it.txMessages + 1,
                                txBytes = it.txBytes + item.frameBytes.size,
                                queueDepth = writeQueue.depth(),
                                coalescedOrDroppedTelemetry = writeQueue.droppedTelemetryCount()
                            )
                        }
                    } catch (ioe: IOException) {
                        writeQueue.finishInFlight(false)
                        incrementCounters { it.copy(txErrors = it.txErrors + 1) }
                        if (!manualDisconnectRequested) {
                            closeSocketAndStreams()
                            handleUnexpectedDisconnect("RFCOMM write failed: ${ioe.message}")
                        }
                        break
                    }
                }
            } finally {
                writerDrainScheduled.set(false)
                updateQueueStats()
                if (writeQueue.depth() > 0 && isReady) {
                    scheduleWriterDrain()
                }
            }
        }
    }

    private fun handleUnexpectedDisconnect(reason: String) {
        closeSocketAndStreams()
        val ctx = appContext
        val adapter = ctx?.let { BlePermissionHelper.getBluetoothAdapter(it) }
        val btOn = ctx != null && BlePermissionHelper.isBluetoothEnabled(ctx)
        val addr = targetDeviceAddress
        val name = targetDeviceName ?: addr

        if (!hasEstablishedSession) {
            targetDeviceAddress = null
            targetDeviceName = null
            ctx?.let { VisteonBleService.stop(it) }
            _uiState.value = _uiState.value.copy(
                connectionState = DashboardConnectionState.DISCONNECTED,
                selectedDeviceAddress = null,
                selectedDeviceName = null,
                selectedDeviceBonded = false,
                selectedDeviceAuthorized = false,
                lastErrorMessage = "Could not connect to ${name ?: "device"}. Make sure dashboard is powered on and nearby.",
                lastAttemptedAddress = addr,
                lastAttemptedName = name,
                counters = _uiState.value.counters.copy(queueDepth = 0),
                lastStatusBanner = "Connection failed for ${name ?: "device"} ($reason)"
            )
            callbacks?.onTransportDisconnected(transportType, reason)
            logEvent("RFCOMM initial connect failed ($reason); skipped auto-reconnect")
            return
        }

        if (manualDisconnectRequested || addr == null || !btOn || adapter == null || reconnectAttempt >= VisteonClassicConstants.MAX_RECONNECT_ATTEMPTS) {
            hasEstablishedSession = false
            targetDeviceAddress = null
            targetDeviceName = null
            ctx?.let { VisteonBleService.stop(it) }
            _uiState.value = _uiState.value.copy(
                connectionState = DashboardConnectionState.DISCONNECTED,
                selectedDeviceAddress = null,
                selectedDeviceName = null,
                selectedDeviceBonded = false,
                selectedDeviceAuthorized = false,
                lastErrorMessage = if (!manualDisconnectRequested && addr != null) {
                    "Lost connection to ${name ?: "device"}"
                } else {
                    null
                },
                lastAttemptedAddress = addr,
                lastAttemptedName = name,
                counters = _uiState.value.counters.copy(queueDepth = 0),
                lastStatusBanner = "RFCOMM disconnected ($reason)"
            )
            callbacks?.onTransportDisconnected(transportType, reason)
            logEvent("RFCOMM stopped without reconnect ($reason)")
            return
        }

        reconnectAttempt++
        val delayMs = VisteonClassicConstants.RECONNECT_BASE_DELAY_MS * (1L shl (reconnectAttempt - 1))
        incrementCounters { it.copy(reconnectAttempts = it.reconnectAttempts + 1) }
        _uiState.value = _uiState.value.copy(
            connectionState = DashboardConnectionState.RECONNECTING,
            lastStatusBanner = "RFCOMM reconnecting ($reconnectAttempt/${VisteonClassicConstants.MAX_RECONNECT_ATTEMPTS}) in ${delayMs / 1000}s..."
        )
        logEvent("Scheduling RFCOMM reconnect #$reconnectAttempt in ${delayMs}ms ($reason)")

        reconnectJob?.cancel()
        reconnectJob = ioScope.launch {
            delay(delayMs)
            if (!manualDisconnectRequested && targetDeviceAddress == addr && BlePermissionHelper.isBluetoothEnabled(ctx)) {
                try {
                    val device = adapter.getRemoteDevice(addr)
                    if (device.bondState == BluetoothDevice.BOND_BONDED) {
                        connectSocketInternal(device, name ?: addr)
                    } else {
                        _uiState.value = _uiState.value.copy(
                            connectionState = DashboardConnectionState.ERROR,
                            lastStatusBanner = "Reconnect halted: device no longer paired"
                        )
                    }
                } catch (e: Exception) {
                    logEvent("Reconnect error: ${e.message}")
                }
            }
        }
    }

    private fun closeSocketAndStreams() {
        connectJob?.cancel()
        connectJob = null
        readerJob?.cancel()
        readerJob = null
        writeQueue.clear()

        val inStream = activeInput
        val outStream = activeOutput
        val sock = activeSocket
        activeInput = null
        activeOutput = null
        activeSocket = null

        try {
            inStream?.close()
        } catch (_: Exception) {
        }
        try {
            outStream?.close()
        } catch (_: Exception) {
        }
        closeQuietly(sock)
    }

    private fun closeQuietly(socket: BluetoothSocket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun refreshPairedDevices() {
        val ctx = appContext ?: return
        val adapter = BlePermissionHelper.getBluetoothAdapter(ctx)
        if (adapter == null || !BlePermissionHelper.hasConnectPermission(ctx) || !BlePermissionHelper.isBluetoothEnabled(ctx)) {
            _uiState.value = _uiState.value.copy(pairedDevices = emptyList())
            return
        }

        val paired = try {
            adapter.bondedDevices.orEmpty().map { dev ->
                val addr = dev.address.uppercase()
                ClassicBluetoothDevice(
                    address = addr,
                    name = dev.name ?: addr,
                    isBonded = true,
                    isAuthorized = authorizedStore?.isAuthorized(addr) == true
                )
            }.sortedByDescending { it.isAuthorized }
        } catch (se: SecurityException) {
            Timber.w(se, "Unable to read bonded devices")
            emptyList()
        }
        _uiState.value = _uiState.value.copy(pairedDevices = paired)
    }

    private fun refreshDiscoveredBondFlags(address: String, bondState: Int) {
        synchronized(discoveredMap) {
            val existing = discoveredMap[address] ?: return
            discoveredMap[address] = existing.copy(
                isBonded = bondState == BluetoothDevice.BOND_BONDED,
                isBonding = bondState == BluetoothDevice.BOND_BONDING
            )
            _uiState.value = _uiState.value.copy(discoveredDevices = discoveredMap.values.toList())
        }
    }

    private fun refreshDiscoveredAuthorizationFlags() {
        synchronized(discoveredMap) {
            val updated = discoveredMap.mapValues { (addr, dev) ->
                dev.copy(isAuthorized = authorizedStore?.isAuthorized(addr) == true)
            }
            discoveredMap.clear()
            discoveredMap.putAll(updated)
            _uiState.value = _uiState.value.copy(discoveredDevices = discoveredMap.values.toList())
        }
    }

    private fun registerDiscoveryReceiverIfNeeded(ctx: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        try {
            ContextCompat.registerReceiver(ctx, discoveryAndBondReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            receiverRegistered.set(false)
            Timber.w(e, "Failed registering Classic discovery receiver")
        }
    }

    @Suppress("DEPRECATION")
    private fun getDeviceExtra(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun updateQueueStats() {
        _uiState.value = _uiState.value.copy(
            counters = _uiState.value.counters.copy(
                queueDepth = writeQueue.depth(),
                coalescedOrDroppedTelemetry = writeQueue.droppedTelemetryCount()
            )
        )
    }

    private fun updateBanner(banner: String) {
        _uiState.value = _uiState.value.copy(lastStatusBanner = banner)
    }

    private inline fun incrementCounters(transform: (ClassicCounters) -> ClassicCounters) {
        _uiState.value = _uiState.value.copy(counters = transform(_uiState.value.counters))
    }

    private fun logEvent(message: String) {
        Timber.d("[VisteonClassic] %s", message)
        callbacks?.onDiagnosticEvent("CLASSIC", message)
    }
}
