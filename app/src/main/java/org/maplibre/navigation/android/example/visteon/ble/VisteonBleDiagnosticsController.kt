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

/**
 * Shared ViewBinding controller driving both [VisteonBleDiagnosticsActivity] and the
 * in-place [VisteonBleDiagnosticsDialogFragment] overlay during active navigation.
 *
 * Registers/unregisters a lifecycle-safe [BluetoothAdapter.ACTION_STATE_CHANGED] receiver
 * on [onStart]/[onStop] and refreshes permissions/adapter state on [onResume].
 */
class VisteonBleDiagnosticsController(
    private val context: Context,
    private val binding: ActivityVisteonBleDiagnosticsBinding,
    private val lifecycleOwner: LifecycleOwner,
    private val onRequestPermissions: () -> Unit,
    private val onRequestBluetoothEnable: () -> Unit,
    private val onCloseRequested: (() -> Unit)? = null
) : DefaultLifecycleObserver {

    private lateinit var deviceAdapter: BleScanDeviceAdapter
    private var receiverRegistered = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                VisteonBleManager.onBluetoothAdapterStateChanged(state)
            }
        }
    }

    fun attach() {
        VisteonBleManager.init(context)
        lifecycleOwner.lifecycle.addObserver(this)
        setupScanList()
        setupControls()
        setupDebugLoopbackControls()
        observeBleState()
    }

    override fun onStart(owner: LifecycleOwner) {
        registerBluetoothReceiverSafely()
        VisteonBleManager.refreshEnvironmentStatus()
    }

    override fun onResume(owner: LifecycleOwner) {
        VisteonBleManager.refreshEnvironmentStatus()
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

    private fun setupScanList() {
        deviceAdapter = BleScanDeviceAdapter(
            onConnectClicked = { device ->
                VisteonBleManager.authorizeAndConnect(device.address, device.name)
            },
            onRevokeClicked = { device ->
                VisteonBleManager.revokeAuthorization(device.address)
            }
        )
        binding.rvScanResults.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = deviceAdapter
        }
    }

    private fun setupControls() {
        if (onCloseRequested != null) {
            binding.btnCloseDiagnostics.visibility = View.VISIBLE
            binding.btnCloseDiagnostics.setOnClickListener { onCloseRequested.invoke() }
        } else {
            binding.btnCloseDiagnostics.visibility = View.GONE
        }

        binding.btnGrantPermissions.setOnClickListener {
            onRequestPermissions()
        }

        binding.btnScanToggle.setOnClickListener {
            val state = VisteonBleManager.uiState.value
            if (state.isScanning) {
                VisteonBleManager.stopScan()
            } else {
                if (!BlePermissionHelper.hasAllCoreBlePermissions(context)) {
                    onRequestPermissions()
                    return@setOnClickListener
                }
                if (!BlePermissionHelper.isBluetoothEnabled(context)) {
                    onRequestBluetoothEnable()
                    return@setOnClickListener
                }
                VisteonBleManager.startScan()
            }
        }

        binding.btnDisconnect.setOnClickListener {
            VisteonBleManager.disconnect(manual = true)
        }
    }

    private fun setupDebugLoopbackControls() {
        if (!BuildConfig.DEBUG) {
            binding.cardLoopbackTest.visibility = View.GONE
            return
        }

        binding.cardLoopbackTest.visibility = View.VISIBLE
        binding.switchInspectLiveTelemetry.isChecked =
            VisteonBleManager.uiState.value.liveTelemetryInspectionEnabled
        binding.switchInspectLiveTelemetry.setOnCheckedChangeListener { _, checked ->
            VisteonBleManager.setLiveTelemetryInspectionEnabled(checked)
        }

        binding.btnLoopPing.setOnClickListener {
            VisteonBleManager.runLoopbackSelfTest(BleCommandName.PING, VisteonBleConstants.DEFAULT_MTU)
        }
        binding.btnLoopGetNav.setOnClickListener {
            VisteonBleManager.runLoopbackSelfTest(BleCommandName.GET_NAV, VisteonBleConstants.DEFAULT_MTU)
        }
        binding.btnLoopMute.setOnClickListener {
            VisteonBleManager.runLoopbackSelfTest(BleCommandName.MUTE_NAV, VisteonBleConstants.DEFAULT_MTU)
        }
        binding.btnLoopUnmute.setOnClickListener {
            VisteonBleManager.runLoopbackSelfTest(BleCommandName.UNMUTE_NAV, VisteonBleConstants.DEFAULT_MTU)
        }
        binding.btnLoopStopNav.setOnClickListener {
            VisteonBleManager.runLoopbackSelfTest(BleCommandName.STOP_NAV, VisteonBleConstants.DEFAULT_MTU)
        }
        binding.btnLoopReservedMedia.setOnClickListener {
            VisteonBleManager.runLoopbackSelfTest("MEDIA_PLAY", VisteonBleConstants.DEFAULT_MTU)
        }
        binding.btnRunProtocolTest.setOnClickListener {
            val report = VisteonBleManager.runProtocolVerificationSuite()
            if (report != null) {
                val statusLabel = if (report.overallPassed) "PASS" else "FAIL"
                Toast.makeText(
                    context,
                    "Simulated Protocol Test (MTU 23 & 247): $statusLabel",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun observeBleState() {
        lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                VisteonBleManager.uiState.collect { ui ->
                    renderState(ui)
                }
            }
        }
    }

    private fun renderState(ui: VisteonBleUiState) {
        val permText = if (ui.hasBlePermissions) "GRANTED" else "MISSING"
        val adapterText = when {
            !ui.isBluetoothAdapterAvailable -> "UNAVAILABLE"
            ui.isBluetoothEnabled -> "ENABLED"
            else -> "DISABLED"
        }
        binding.tvEnvironmentStatus.text =
            "Permissions: $permText | BT Adapter: $adapterText | Auth Devices: ${ui.authorizedAddresses.size}"

        binding.tvConnectionState.text = "Physical BLE State: ${ui.connectionState.name}"
        val capText = ui.deviceInfo?.let {
            " | FW:${it.firmwareVersion ?: "?"} Caps:${it.capabilities.joinToString(",")}"
        } ?: ""
        val devText = ui.connectedDeviceName?.let {
            "$it (${ui.connectedDeviceAddress ?: "--"})$capText"
        } ?: "No physical BLE peripheral connected"
        binding.tvDeviceAndMtu.text =
            "Device: $devText\nMTU: ${ui.negotiatedMtu} B (ATT payload=${ui.attPayloadSize} B)"

        binding.tvStatusBanner.text = "Status: ${ui.lastStatusBanner}"
        binding.btnScanToggle.text = if (ui.isScanning) "Stop Scan" else "Scan BLE"

        if (binding.switchInspectLiveTelemetry.isChecked != ui.liveTelemetryInspectionEnabled) {
            binding.switchInspectLiveTelemetry.setOnCheckedChangeListener(null)
            binding.switchInspectLiveTelemetry.isChecked = ui.liveTelemetryInspectionEnabled
            binding.switchInspectLiveTelemetry.setOnCheckedChangeListener { _, checked ->
                VisteonBleManager.setLiveTelemetryInspectionEnabled(checked)
            }
        }

        deviceAdapter.submitList(ui.scanResults)
        binding.tvNoScanResults.visibility = if (ui.scanResults.isEmpty()) View.VISIBLE else View.GONE

        val c = ui.counters
        binding.tvCounters.text =
            "TX Msgs: ${c.txMessages} | TX Pkts: ${c.txPackets} | TX Errs: ${c.txErrors}\n" +
                "RX Cmds: ${c.rxCommands} | RX Pkts: ${c.rxPackets} | Rejected/Malformed: ${c.rxMalformedOrRejected}\n" +
                "Dup/Unauth Dropped: ${c.duplicateOrUnauthorizedDropped} | Reconnects: ${c.reconnectCount} | Loopbacks: ${c.loopbackRuns}"

        val txSourceTag = if (ui.connectionState == BleConnectionState.READY) {
            "Physical BLE TX"
        } else {
            "Simulated Local Inspection"
        }
        binding.tvTelemetryHeader.text =
            "Latest Outgoing Navigation Payload ($txSourceTag | ${ui.latestOutgoingPacketCount} pkts)"
        binding.tvLatestTelemetryJson.text = ui.latestOutgoingTelemetryJson ?: "(none yet)"

        renderProtocolVerification(ui.protocolVerificationReport)

        binding.tvLoopbackSummary.text = ui.loopbackLastSummary ?: "Loopback idle."
        binding.tvCommandLogs.text = if (ui.commandLogs.isEmpty()) {
            "(none)"
        } else {
            ui.commandLogs.asReversed().joinToString("\n")
        }
        binding.tvDiagnosticLogs.text = if (ui.diagnosticLogs.isEmpty()) {
            "(none)"
        } else {
            ui.diagnosticLogs.asReversed().joinToString("\n")
        }
    }

    private fun renderProtocolVerification(report: BleDualMtuVerificationReport?) {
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

    private fun passFail(value: Boolean): String = if (value) "PASS" else "FAIL"
}
