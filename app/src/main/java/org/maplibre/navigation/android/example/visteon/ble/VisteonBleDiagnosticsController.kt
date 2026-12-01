package org.maplibre.navigation.android.example.visteon.ble

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.databinding.ActivityVisteonBleDiagnosticsBinding
import org.maplibre.navigation.android.example.visteon.classic.ClassicDeviceAdapter
import org.maplibre.navigation.android.example.visteon.classic.RfcommVerificationReport
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommUiState
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType

/**
 * Shared ViewBinding controller driving both [VisteonBleDiagnosticsActivity] and
 * [VisteonBleDiagnosticsDialogFragment] across both transports:
 * - Bluetooth Classic RFCOMM (primary default)
 * - BLE GATT (alternative)
 */
class VisteonBleDiagnosticsController(
    private val context: Context,
    private val binding: ActivityVisteonBleDiagnosticsBinding,
    private val lifecycleOwner: LifecycleOwner,
    private val onRequestPermissions: () -> Unit,
    private val onRequestBluetoothEnable: () -> Unit,
    private val onCloseRequested: (() -> Unit)? = null
) : DefaultLifecycleObserver {

    private lateinit var bleDeviceAdapter: BleScanDeviceAdapter
    private lateinit var classicPairedAdapter: ClassicDeviceAdapter
    private lateinit var classicDiscoveredAdapter: ClassicDeviceAdapter
    private var receiverRegistered = false
    private var isUpdatingTransportUi = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                VisteonCommCoordinator.onBluetoothAdapterStateChanged(state)
            }
        }
    }

    fun attach() {
        VisteonCommCoordinator.init(context)
        lifecycleOwner.lifecycle.addObserver(this)
        setupDeviceLists()
        setupControls()
        setupDebugLoopbackControls()
        observeCommState()
    }

    override fun onStart(owner: LifecycleOwner) {
        registerBluetoothReceiverSafely()
        VisteonCommCoordinator.refreshEnvironmentStatus()
    }

    override fun onResume(owner: LifecycleOwner) {
        VisteonCommCoordinator.refreshEnvironmentStatus()
    }

    override fun onStop(owner: LifecycleOwner) {
        unregisterBluetoothReceiverSafely()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        unregisterBluetoothReceiverSafely()
        owner.lifecycle.removeObserver(this)
    }

    private fun registerBluetoothReceiverSafely() {
        if (receiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                context,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        } catch (_: Exception) {
            receiverRegistered = false
        }
    }

    private fun unregisterBluetoothReceiverSafely() {
        if (!receiverRegistered) return
        try {
            context.unregisterReceiver(bluetoothStateReceiver)
        } catch (_: Exception) {
        } finally {
            receiverRegistered = false
        }
    }

    private fun setupDeviceLists() {
        bleDeviceAdapter = BleScanDeviceAdapter(
            onConnectClicked = { device ->
                VisteonCommCoordinator.connectBleDevice(device.address, device.name)
            },
            onRevokeClicked = { device ->
                VisteonCommCoordinator.revokeAuthorization(device.address)
            }
        )
        binding.rvScanResults.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = bleDeviceAdapter
        }

        classicPairedAdapter = ClassicDeviceAdapter(
            onConnectClicked = { device ->
                VisteonCommCoordinator.connectClassicDevice(device.address, device.name)
            },
            onRevokeClicked = { device ->
                VisteonCommCoordinator.revokeAuthorization(device.address)
            }
        )
        binding.rvClassicPaired.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = classicPairedAdapter
        }

        classicDiscoveredAdapter = ClassicDeviceAdapter(
            onConnectClicked = { device ->
                VisteonCommCoordinator.connectClassicDevice(device.address, device.name)
            },
            onRevokeClicked = { device ->
                VisteonCommCoordinator.revokeAuthorization(device.address)
            }
        )
        binding.rvClassicDiscovered.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = classicDiscoveredAdapter
        }
    }

    private fun setupControls() {
        if (onCloseRequested != null) {
            binding.btnCloseDiagnostics.visibility = View.VISIBLE
            binding.btnCloseDiagnostics.setOnClickListener { onCloseRequested.invoke() }
        } else {
            binding.btnCloseDiagnostics.visibility = View.GONE
        }

        // Sync initial radio state from coordinator before attaching listener
        syncTransportRadioSelection(VisteonCommCoordinator.uiState.value.selectedTransport)

        binding.rgTransportSelector.setOnCheckedChangeListener { _, checkedId ->
            val targetTransport = shouldDispatchTransportChange(
                isUpdatingUi = isUpdatingTransportUi,
                checkedId = checkedId,
                classicId = binding.rbTransportClassic.id,
                bleId = binding.rbTransportBle.id,
                currentTransport = VisteonCommCoordinator.uiState.value.selectedTransport
            )
            if (targetTransport != null) {
                VisteonCommCoordinator.selectTransport(targetTransport)
            }
        }

        binding.btnGrantPermissions.setOnClickListener {
            onRequestPermissions()
        }

        binding.btnScanToggle.setOnClickListener {
            val ui = VisteonCommCoordinator.uiState.value
            if (!BlePermissionHelper.hasAllCoreBlePermissions(context)) {
                onRequestPermissions()
                return@setOnClickListener
            }
            if (!BlePermissionHelper.isBluetoothEnabled(context)) {
                onRequestBluetoothEnable()
                return@setOnClickListener
            }

            if (ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
                if (ui.classicState.isDiscovering) {
                    VisteonCommCoordinator.stopClassicDiscovery()
                } else {
                    VisteonCommCoordinator.startClassicDiscovery()
                }
            } else {
                if (ui.bleState.isScanning) {
                    VisteonCommCoordinator.stopBleScan()
                } else {
                    VisteonCommCoordinator.startBleScan()
                }
            }
        }

        binding.btnDisconnect.setOnClickListener {
            VisteonCommCoordinator.disconnectActiveTransport()
        }
    }

    private fun setupDebugLoopbackControls() {
        if (!BuildConfig.DEBUG) {
            binding.cardLoopbackTest.visibility = View.GONE
            return
        }

        binding.cardLoopbackTest.visibility = View.VISIBLE
        binding.switchInspectLiveTelemetry.isChecked =
            VisteonCommCoordinator.uiState.value.liveTelemetryInspectionEnabled
        binding.switchInspectLiveTelemetry.setOnCheckedChangeListener { _, checked ->
            VisteonCommCoordinator.setLiveTelemetryInspectionEnabled(checked)
        }

        val dispatchLoopCmd: (String) -> Unit = { cmd ->
            if (VisteonCommCoordinator.uiState.value.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
                VisteonCommCoordinator.runClassicLoopbackCommand(cmd)
            } else {
                VisteonCommCoordinator.runBleLoopbackCommand(cmd)
            }
        }

        binding.btnLoopPing.setOnClickListener { dispatchLoopCmd(BleCommandName.PING) }
        binding.btnLoopGetNav.setOnClickListener { dispatchLoopCmd(BleCommandName.GET_NAV) }
        binding.btnLoopMute.setOnClickListener { dispatchLoopCmd(BleCommandName.MUTE_NAV) }
        binding.btnLoopUnmute.setOnClickListener { dispatchLoopCmd(BleCommandName.UNMUTE_NAV) }
        binding.btnLoopStopNav.setOnClickListener { dispatchLoopCmd(BleCommandName.STOP_NAV) }
        binding.btnLoopReservedMedia.setOnClickListener { dispatchLoopCmd("MEDIA_PLAY") }

        binding.btnRunProtocolTest.setOnClickListener {
            if (VisteonCommCoordinator.uiState.value.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
                val report = VisteonCommCoordinator.runClassicVerificationSuite()
                val label = if (report?.overallPassed == true) "PASS" else "FAIL"
                Toast.makeText(context, "RFCOMM Framing Test: $label", Toast.LENGTH_SHORT).show()
            } else {
                val report = VisteonCommCoordinator.runBleProtocolVerificationSuite()
                val label = if (report?.overallPassed == true) "PASS" else "FAIL"
                Toast.makeText(context, "BLE Protocol Test (MTU 23 & 247): $label", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun observeCommState() {
        lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                VisteonCommCoordinator.uiState.collect { ui ->
                    renderState(ui)
                }
            }
        }
    }

    private fun renderState(ui: VisteonCommUiState) {
        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
        syncTransportRadioSelection(ui.selectedTransport)

        val permText = if (ui.hasPermissions) "GRANTED" else "MISSING"
        val adapterText = when {
            !ui.isBluetoothAdapterAvailable -> "UNAVAILABLE"
            ui.isBluetoothEnabled -> "ENABLED"
            else -> "DISABLED"
        }
        binding.tvEnvironmentStatus.text =
            "Transport: ${ui.selectedTransport.displayName}\nPermissions: $permText | BT Adapter: $adapterText | Auth Devices: ${ui.authorizedAddresses.size}"

        if (binding.switchInspectLiveTelemetry.isChecked != ui.liveTelemetryInspectionEnabled) {
            binding.switchInspectLiveTelemetry.setOnCheckedChangeListener(null)
            binding.switchInspectLiveTelemetry.isChecked = ui.liveTelemetryInspectionEnabled
            binding.switchInspectLiveTelemetry.setOnCheckedChangeListener { _, checked ->
                VisteonCommCoordinator.setLiveTelemetryInspectionEnabled(checked)
            }
        }

        if (isClassic) {
            renderClassicPanel(ui)
        } else {
            renderBlePanel(ui)
        }

        val isReadyPhysical = if (isClassic) {
            ui.classicState.connectionState == DashboardConnectionState.READY
        } else {
            ui.bleState.connectionState == BleConnectionState.READY
        }

        val txSourceTag = if (isReadyPhysical) {
            if (isClassic) "Physical RFCOMM TX" else "Physical BLE TX"
        } else {
            "Simulated Local Inspection"
        }
        val frameInfo = if (isClassic) {
            "${ui.latestOutgoingPayloadBytes} B RFCOMM"
        } else {
            "${ui.latestOutgoingPayloadBytes} B | ${ui.latestOutgoingBlePackets} BLE pkts"
        }
        binding.tvTelemetryHeader.text = "Latest Outgoing Navigation Payload ($txSourceTag | $frameInfo)"
        binding.tvLatestTelemetryJson.text = ui.latestOutgoingTelemetryJson ?: "(none yet)"

        binding.tvCommandLogs.text = if (ui.commandLogs.isEmpty()) "(none)" else ui.commandLogs.asReversed().joinToString("\n")
        binding.tvDiagnosticLogs.text = if (ui.diagnosticLogs.isEmpty()) "(none)" else ui.diagnosticLogs.asReversed().joinToString("\n")
    }

    private fun renderClassicPanel(ui: VisteonCommUiState) {
        val cs = ui.classicState
        binding.cardClassicDevices.visibility = View.VISIBLE
        binding.cardBleDevices.visibility = View.GONE

        binding.tvConnectionState.text = "Physical RFCOMM State: ${cs.connectionState.name}"
        val selText = cs.selectedDeviceName?.let {
            "$it (${cs.selectedDeviceAddress ?: "--"}) | Bonded=${cs.selectedDeviceBonded} | Auth=${cs.selectedDeviceAuthorized}"
        } ?: "No physical Classic RFCOMM peer connected"
        binding.tvDeviceAndMtu.text =
            "Selected Peer: $selText\nService UUID: ${org.maplibre.navigation.android.example.visteon.classic.VisteonClassicConstants.RFCOMM_SERVICE_UUID}"
        binding.tvStatusBanner.text = "Status: ${cs.lastStatusBanner}"
        binding.btnScanToggle.text = if (cs.isDiscovering) "Stop Discovery" else "Discover"
        binding.btnDisconnect.text = "Disconnect RFCOMM"
        binding.btnRunProtocolTest.text = "Run RFCOMM Framing Test"
        binding.tvCountersTitle.text = "Bluetooth Classic RFCOMM Counters"

        classicPairedAdapter.submitList(cs.pairedDevices)
        binding.tvNoPairedClassic.visibility = if (cs.pairedDevices.isEmpty()) View.VISIBLE else View.GONE

        classicDiscoveredAdapter.submitList(cs.discoveredDevices)
        binding.tvNoDiscoveredClassic.visibility = if (cs.discoveredDevices.isEmpty()) View.VISIBLE else View.GONE

        val c = cs.counters
        binding.tvCounters.text =
            "TX Msgs: ${c.txMessages} | TX Bytes: ${c.txBytes} | Queue Depth: ${c.queueDepth}\n" +
                "RX Msgs: ${c.rxMessages} | RX Bytes: ${c.rxBytes} | Coalesced Telemetry: ${c.coalescedOrDroppedTelemetry}\n" +
                "TX Errs: ${c.txErrors} | RX Errs: ${c.rxErrors} | Malformed Frames: ${c.malformedFrames}\n" +
                "Unauth/Dup Dropped: ${c.unauthorizedOrDupDropped} | Reconnects: ${c.reconnectAttempts} | Loopbacks: ${c.loopbackRuns}"

        renderRfcommVerification(cs.verificationReport)
        binding.tvLoopbackSummary.text = cs.loopbackLastSummary ?: "RFCOMM loopback idle."
    }

    private fun renderBlePanel(ui: VisteonCommUiState) {
        val bs = ui.bleState
        binding.cardClassicDevices.visibility = View.GONE
        binding.cardBleDevices.visibility = View.VISIBLE

        binding.tvConnectionState.text = "Physical BLE State: ${bs.connectionState.name}"
        val capText = bs.deviceInfo?.let {
            " | FW:${it.firmwareVersion ?: "?"} Caps:${it.capabilities.joinToString(",")}"
        } ?: ""
        val devText = bs.connectedDeviceName?.let {
            "$it (${bs.connectedDeviceAddress ?: "--"})$capText"
        } ?: "No physical BLE peripheral connected"
        binding.tvDeviceAndMtu.text =
            "Device: $devText\nMTU: ${bs.negotiatedMtu} B (ATT payload=${bs.attPayloadSize} B)"
        binding.tvStatusBanner.text = "Status: ${bs.lastStatusBanner}"
        binding.btnScanToggle.text = if (bs.isScanning) "Stop Scan" else "Scan BLE"
        binding.btnDisconnect.text = "Disconnect BLE"
        binding.btnRunProtocolTest.text = "Run Protocol Test (MTU 23 & 247)"
        binding.tvCountersTitle.text = "BLE GATT Packet & Error Counters"

        bleDeviceAdapter.submitList(bs.scanResults)
        binding.tvNoScanResults.visibility = if (bs.scanResults.isEmpty()) View.VISIBLE else View.GONE

        val c = bs.counters
        binding.tvCounters.text =
            "TX Msgs: ${c.txMessages} | TX Pkts: ${c.txPackets} | TX Errs: ${c.txErrors}\n" +
                "RX Cmds: ${c.rxCommands} | RX Pkts: ${c.rxPackets} | Rejected/Malformed: ${c.rxMalformedOrRejected}\n" +
                "Dup/Unauth Dropped: ${c.duplicateOrUnauthorizedDropped} | Reconnects: ${c.reconnectCount} | Loopbacks: ${c.loopbackRuns}"

        renderBleVerification(bs.protocolVerificationReport)
        binding.tvLoopbackSummary.text = bs.loopbackLastSummary ?: "BLE loopback idle."
    }

    private fun renderRfcommVerification(report: RfcommVerificationReport?) {
        binding.tvProtocolCardTitle.text = "RFCOMM Framing & Codec Verification (Simulated Local Loopback)"
        if (report == null) {
            binding.tvProtocolOverallBadge.text = "RFCOMM PROTOCOL VERIFICATION: NOT RUN"
            binding.tvProtocolOverallBadge.setTextColor(Color.parseColor("#616161"))
            binding.tvProtocolStageStatus.text = "Tap 'Run RFCOMM Framing Test' or any loopback command."
            binding.tvProtocolStageStatus.setTextColor(Color.parseColor("#424242"))
            binding.tvProtocolMtuDetails.text = ""
            return
        }

        val passColor = Color.parseColor("#2E7D32")
        val failColor = Color.parseColor("#C62828")
        val overall = report.overallPassed

        binding.tvProtocolOverallBadge.text =
            "RFCOMM PROTOCOL VERIFICATION (SIMULATED): ${if (overall) "PASS" else "FAIL"}"
        binding.tvProtocolOverallBadge.setTextColor(if (overall) passColor else failColor)

        binding.tvProtocolStageStatus.text = buildString {
            append("Complete Frame: ${passFail(report.completeFramePassed)}  |  Partial Reads: ${passFail(report.partialReadPassed)}\n")
            append("Multi-Frame: ${passFail(report.multiFramePassed)}  |  UTF-8 Roads/Dest: ${passFail(report.utf8RoadDestPassed)}\n")
            append("InvalidLen Rejected: ${passFail(report.invalidLengthRejectedPassed)}  |  Queue Integrity: ${passFail(report.queueIntegrityPassed)}\n")
            append("Command Round-Trip: ${passFail(report.commandRoundTripPassed)}")
            if (!report.failureDetail.isNullOrBlank()) {
                append("\nError: ${report.failureDetail}")
            }
        }
        binding.tvProtocolStageStatus.setTextColor(if (overall) passColor else failColor)
        binding.tvProtocolMtuDetails.text =
            "Framing: 4-byte uint32 BE length + UTF-8 JSON | Payload=${report.payloadBytes} B | Wire Frame=${report.framedBytes} B"
    }

    private fun renderBleVerification(report: BleDualMtuVerificationReport?) {
        binding.tvProtocolCardTitle.text = "BLE Protocol Verification Result (Simulated Local Codec)"
        if (report == null) {
            binding.tvProtocolOverallBadge.text = "OVERALL PROTOCOL VERIFICATION: NOT RUN"
            binding.tvProtocolOverallBadge.setTextColor(Color.parseColor("#616161"))
            binding.tvProtocolStageStatus.text = "Tap 'Run Protocol Test (MTU 23 & 247)' or any loopback command."
            binding.tvProtocolStageStatus.setTextColor(Color.parseColor("#424242"))
            binding.tvProtocolMtuDetails.text = ""
            return
        }

        val passColor = Color.parseColor("#2E7D32")
        val failColor = Color.parseColor("#C62828")
        val m23 = report.navMtu23
        val m247 = report.navMtu247
        val overallPass = report.overallPassed

        binding.tvProtocolOverallBadge.text =
            "OVERALL PROTOCOL VERIFICATION (SIMULATED): ${if (overallPass) "PASS" else "FAIL"}"
        binding.tvProtocolOverallBadge.setTextColor(if (overallPass) passColor else failColor)

        val encOk = m23.encodingPassed && m247.encodingPassed
        val fragOk = m23.fragmentationPassed && m247.fragmentationPassed
        val reasmOk = m23.reassemblyPassed && m247.reassemblyPassed
        val decOk = m23.decodingPassed && m247.decodingPassed

        binding.tvProtocolStageStatus.text = buildString {
            append("Encoding: ${passFail(encOk)}  |  Fragmentation: ${passFail(fragOk)}\n")
            append("Reassembly: ${passFail(reasmOk)}  |  Decoding: ${passFail(decOk)}")
            val err = m23.failureReason ?: m247.failureReason
            if (!err.isNullOrBlank()) {
                append("\nError: $err")
            }
        }
        binding.tvProtocolStageStatus.setTextColor(if (overallPass) passColor else failColor)

        binding.tvProtocolMtuDetails.text = buildString {
            append(formatMtuLine("MTU 23 (Worst-Case)", m23))
            append("\n")
            append(formatMtuLine("MTU 247 (Target)", m247))
        }
    }

    private fun formatMtuLine(label: String, r: BleMtuVerificationResult): String {
        return buildString {
            append("[$label] type=${r.messageType} | verdict=${passFail(r.overallPassed)}\n")
            append("  MTU=${r.testMtu} B | ATT=${r.attPayloadCapacityBytes} B | Header=${r.frameHeaderBytes} B\n")
            append("  Orig=${r.originalJsonBytes} B | Frags Gen=${r.fragmentsGenerated} | Reasm=${r.fragmentsReassembled}\n")
            append("  Reassembled=${r.reassembledBytes} B | ExactByteEq=${r.exactByteEquality}")
        }
    }

    private fun syncTransportRadioSelection(selected: VisteonTransportType) {
        val (expectClassic, expectBle) = expectedCheckedStates(selected)
        val targetId = if (expectClassic) binding.rbTransportClassic.id else binding.rbTransportBle.id

        val alreadySynced = binding.rgTransportSelector.checkedRadioButtonId == targetId &&
            binding.rbTransportClassic.isChecked == expectClassic &&
            binding.rbTransportBle.isChecked == expectBle
        if (alreadySynced) return

        isUpdatingTransportUi = true
        try {
            binding.rgTransportSelector.check(targetId)
            // Explicitly enforce mutual exclusivity on both child RadioButtons
            if (binding.rbTransportClassic.isChecked != expectClassic) {
                binding.rbTransportClassic.isChecked = expectClassic
            }
            if (binding.rbTransportBle.isChecked != expectBle) {
                binding.rbTransportBle.isChecked = expectBle
            }
        } finally {
            isUpdatingTransportUi = false
        }
    }

    private fun passFail(value: Boolean): String = if (value) "PASS" else "FAIL"

    companion object {
        fun expectedCheckedStates(selected: VisteonTransportType): Pair<Boolean, Boolean> {
            return when (selected) {
                VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM -> true to false
                VisteonTransportType.BLE_GATT -> false to true
            }
        }

        fun shouldDispatchTransportChange(
            isUpdatingUi: Boolean,
            checkedId: Int,
            classicId: Int,
            bleId: Int,
            currentTransport: VisteonTransportType
        ): VisteonTransportType? {
            if (isUpdatingUi) return null
            val requested = when (checkedId) {
                classicId -> VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
                bleId -> VisteonTransportType.BLE_GATT
                else -> return null
            }
            return if (requested != currentTransport) requested else null
        }
    }
}
