package org.maplibre.navigation.android.example.visteon.ble

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.ActivityVisteonBleDiagnosticsBinding
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.classic.ClassicDeviceAdapter
import org.maplibre.navigation.android.example.visteon.classic.RfcommVerificationReport
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommUiState
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.location.SimDrivingMode
import org.maplibre.navigation.android.example.visteon.location.VariableSimulationSnapshot
import org.maplibre.navigation.android.example.visteon.location.VehicleTelemetryState
import org.maplibre.navigation.android.example.visteon.location.VehicleTelemetryStatus
import org.maplibre.navigation.android.example.visteon.media.ArtworkTransferState
import org.maplibre.navigation.android.example.visteon.media.MediaPlaybackState
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaManager
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.android.example.visteon.notifications.NotificationEventType
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPrivacyMode
import org.maplibre.navigation.android.example.visteon.notifications.NotificationSoundMode
import org.maplibre.navigation.android.example.visteon.notifications.SupportedAppCategory
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DeveloperDiagnosticsCategory(val title: String) {
    ALL("All Diagnostics"),
    NAVIGATION("Navigation Diagnostics"),
    BLUETOOTH("Bluetooth Diagnostics"),
    MUSIC("Music Diagnostics"),
    NOTIFICATION("Notification Diagnostics")
}

/**
 * Shared ViewBinding controller driving both [VisteonBleDiagnosticsActivity] and
 * [VisteonBleDiagnosticsDialogFragment] across all 4 Developer Diagnostics categories.
 */
class VisteonBleDiagnosticsController(
    private val context: Context,
    private val binding: ActivityVisteonBleDiagnosticsBinding,
    private val lifecycleOwner: LifecycleOwner,
    private val onRequestPermissions: () -> Unit,
    private val onRequestBluetoothEnable: () -> Unit,
    private val onCloseRequested: (() -> Unit)? = null,
    private val onBackRequested: (() -> Unit)? = null,
    private val initialCategory: DeveloperDiagnosticsCategory = DeveloperDiagnosticsCategory.ALL,
    private val entryMode: DiagnosticEntryMode = DiagnosticEntryPolicy.resolveEntryMode(null, initialCategory)
) : DefaultLifecycleObserver {

    private lateinit var bleDeviceAdapter: BleScanDeviceAdapter
    private lateinit var classicPairedAdapter: ClassicDeviceAdapter
    private lateinit var classicDiscoveredAdapter: ClassicDeviceAdapter
    private var receiverRegistered = false
    private var isUpdatingTransportUi = false
    private var isUpdatingNotifUi = false
    private var isUpdatingNavDevUi = false
    private var isTrackingSeekBar = false
    private var isProgrammaticScroll = false
    private var observeJob: Job? = null
    private var currentCategory: DeveloperDiagnosticsCategory = initialCategory
    private var highlightedCategory: DeveloperDiagnosticsCategory = initialCategory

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
        setupCategoryNavigation()
        setupControls()
        setupNavigationDiagnosticsControls()
        setupMediaDiagnosticsControls()
        setupNotificationDiagnosticsControls()
        setupDebugLoopbackControls()
        applyCategoryFilter(currentCategory)
        observeCommState()
    }

    private fun setupCategoryNavigation() {
        binding.btnBackDiagnostics.setOnClickListener {
            onBackRequested?.invoke() ?: onCloseRequested?.invoke()
        }

        binding.btnDiagCatAll.setOnClickListener {
            applyCategoryFilter(DeveloperDiagnosticsCategory.ALL)
            scrollContentToTop()
        }
        binding.btnDiagCatNav.setOnClickListener {
            applyCategoryFilter(DeveloperDiagnosticsCategory.NAVIGATION)
            scrollContentToTop()
        }
        binding.btnDiagCatBt.setOnClickListener {
            applyCategoryFilter(DeveloperDiagnosticsCategory.BLUETOOTH)
            scrollContentToTop()
        }
        binding.btnDiagCatMusic.setOnClickListener {
            applyCategoryFilter(DeveloperDiagnosticsCategory.MUSIC)
            scrollContentToTop()
        }
        binding.btnDiagCatNotif.setOnClickListener {
            applyCategoryFilter(DeveloperDiagnosticsCategory.NOTIFICATION)
            scrollContentToTop()
        }

        binding.svDiagContent.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (isProgrammaticScroll || currentCategory != DeveloperDiagnosticsCategory.ALL) {
                return@setOnScrollChangeListener
            }
            val nextHighlighted = resolveVisibleCategoryForScroll(scrollY)
            if (nextHighlighted != highlightedCategory) {
                updateCategoryTabHighlight(nextHighlighted)
            }
        }
    }

    private fun scrollContentToTop() {
        isProgrammaticScroll = true
        binding.svDiagContent.post {
            binding.svDiagContent.scrollTo(0, 0)
            binding.svDiagContent.post { isProgrammaticScroll = false }
        }
    }

    private fun resolveVisibleCategoryForScroll(scrollY: Int): DeveloperDiagnosticsCategory {
        if (scrollY <= 16) return DeveloperDiagnosticsCategory.ALL
        val anchorY = scrollY + (binding.svDiagContent.height / 4).coerceAtLeast(48)
        val sections = listOf(
            DeveloperDiagnosticsCategory.NAVIGATION to binding.cardNavDiagnostics,
            DeveloperDiagnosticsCategory.BLUETOOTH to binding.cardBluetoothConnection,
            DeveloperDiagnosticsCategory.MUSIC to binding.cardMediaDiagnostics,
            DeveloperDiagnosticsCategory.NOTIFICATION to binding.cardNotificationsDiagnostics
        ).filter { (_, view) -> view.visibility == View.VISIBLE }

        var active = DeveloperDiagnosticsCategory.ALL
        for ((cat, view) in sections) {
            if (view.top <= anchorY) {
                active = cat
            }
        }
        return active
    }

    private fun updateCategoryTabHighlight(target: DeveloperDiagnosticsCategory) {
        highlightedCategory = target
        val activeBg = ContextCompat.getColor(context, R.color.visteon_accent_purple)
        val inactiveBg = Color.TRANSPARENT
        val activeText = ContextCompat.getColor(context, R.color.white)
        val inactiveText = ContextCompat.getColor(context, R.color.visteon_text_primary)
        val pillMap = listOf(
            binding.btnDiagCatAll to DeveloperDiagnosticsCategory.ALL,
            binding.btnDiagCatNav to DeveloperDiagnosticsCategory.NAVIGATION,
            binding.btnDiagCatBt to DeveloperDiagnosticsCategory.BLUETOOTH,
            binding.btnDiagCatMusic to DeveloperDiagnosticsCategory.MUSIC,
            binding.btnDiagCatNotif to DeveloperDiagnosticsCategory.NOTIFICATION
        )
        var selectedBtn: View? = null
        pillMap.forEach { (btn, cat) ->
            val selected = cat == highlightedCategory
            btn.setBackgroundColor(if (selected) activeBg else inactiveBg)
            btn.setTextColor(if (selected) activeText else inactiveText)
            if (selected) selectedBtn = btn
        }
        selectedBtn?.let { btn ->
            binding.hsvDiagCategories.post {
                val targetX = (btn.left - (binding.hsvDiagCategories.width - btn.width) / 2)
                    .coerceAtLeast(0)
                binding.hsvDiagCategories.smoothScrollTo(targetX, 0)
            }
        }
    }

    private fun applyCategoryFilter(category: DeveloperDiagnosticsCategory) {
        currentCategory = if (entryMode == DiagnosticEntryMode.SINGLE_CATEGORY &&
            category == DeveloperDiagnosticsCategory.ALL
        ) {
            initialCategory
        } else {
            category
        }

        val ui = VisteonCommCoordinator.uiState.value
        val plan = DiagnosticEntryPolicy.resolveVisibility(
            entryMode = entryMode,
            selectedCategory = currentCategory,
            transport = ui.selectedTransport,
            isDebug = BuildConfig.DEBUG
        )

        binding.tvHeaderTitle.text = plan.headerTitle
        binding.hsvDiagCategories.visibility = if (plan.showCategorySelector) View.VISIBLE else View.GONE
        binding.btnBackDiagnostics.visibility = if (plan.showBackButton && onBackRequested != null) View.VISIBLE else View.GONE
        binding.btnCloseDiagnostics.visibility = if (plan.showCloseButton && onCloseRequested != null) View.VISIBLE else View.GONE

        updateCategoryTabHighlight(currentCategory)

        binding.cardNavDiagnostics.visibility = if (plan.showNavDiagnostics) View.VISIBLE else View.GONE
        binding.cardNavTelemetryJson.visibility = if (plan.showNavTelemetryJson) View.VISIBLE else View.GONE
        binding.cardBluetoothConnection.visibility = if (plan.showBluetoothConnection) View.VISIBLE else View.GONE
        binding.cardClassicDevices.visibility = if (plan.showClassicDevices) View.VISIBLE else View.GONE
        binding.cardBleDevices.visibility = if (plan.showBleDevices) View.VISIBLE else View.GONE
        binding.cardCounters.visibility = if (plan.showCounters) View.VISIBLE else View.GONE
        binding.cardCommandLogs.visibility = if (plan.showCommandLogs) View.VISIBLE else View.GONE
        binding.cardDiagnosticLogs.visibility = if (plan.showDiagnosticLogs) View.VISIBLE else View.GONE
        binding.cardLoopbackTest.visibility = if (plan.showLoopbackTest) View.VISIBLE else View.GONE
        binding.cardMediaDiagnostics.visibility = if (plan.showMediaDiagnostics) View.VISIBLE else View.GONE
        binding.cardNotificationsDiagnostics.visibility = if (plan.showNotificationsDiagnostics) View.VISIBLE else View.GONE
    }

    private fun setupNavigationDiagnosticsControls() {
        binding.switchDevSimulateNav.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingNavDevUi) {
                VisteonAppPreferences.setSimulateNavigationEnabled(checked)
            }
        }
        binding.btnNavDiagSimOffRoute.setOnClickListener {
            val nav = VisteonNavigationBridge.navigationState.value
            if (nav.isNavigating && nav.isSimulated) {
                VisteonNavigationBridge.triggerSimulatedOffRoute()
                Toast.makeText(context, "Simulated off-route triggered", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Start simulated navigation first", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnNavDiagVerifyProtocol.setOnClickListener {
            if (VisteonCommCoordinator.uiState.value.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
                val report = VisteonCommCoordinator.runClassicVerificationSuite()
                Toast.makeText(context, "RFCOMM Nav Protocol: ${if (report?.overallPassed == true) "PASS" else "FAIL"}", Toast.LENGTH_SHORT).show()
            } else {
                val report = VisteonCommCoordinator.runBleProtocolVerificationSuite()
                Toast.makeText(context, "BLE Nav Protocol (MTU 23 & 247): ${if (report?.overallPassed == true) "PASS" else "FAIL"}", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnNavDiagVerifyRouteLoop.setOnClickListener {
            val ok = VisteonCommCoordinator.runRouteLoopbackVerification()
            Toast.makeText(context, "Route Loopback: ${if (ok) "PASS" else "FAIL"}", Toast.LENGTH_SHORT).show()
        }
        binding.switchDevDashboardTracking.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingNavDevUi) {
                VisteonCommCoordinator.setDashboardTrackingEnabled(checked)
            }
        }
        binding.seekNavSimTargetSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !isUpdatingNavDevUi) {
                    VisteonNavigationBridge.simSetTargetSpeedKmh(progress.toFloat())
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.btnNavSimAuto.setOnClickListener { VisteonNavigationBridge.simSetAutoProfile() }
        binding.btnNavSimAccel.setOnClickListener { VisteonNavigationBridge.simAccelerate(15f) }
        binding.btnNavSimBrake.setOnClickListener { VisteonNavigationBridge.simBrake(15f) }
        binding.btnNavSimCruise.setOnClickListener { VisteonNavigationBridge.simCruise() }
        binding.btnNavSimStop.setOnClickListener { VisteonNavigationBridge.simStop() }
        binding.btnNavSimReset.setOnClickListener { VisteonNavigationBridge.simReset() }
        binding.seekNavSimSpeedLimit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !isUpdatingNavDevUi) {
                    val limit = if (progress < 20) null else progress.toFloat()
                    VisteonNavigationBridge.simSetSimulatedSpeedLimitKmh(limit)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.btnNavSimOverspeed.setOnClickListener { VisteonNavigationBridge.simTriggerOverspeed() }
        binding.btnNavSimHarshBrake.setOnClickListener { VisteonNavigationBridge.simTriggerHarshBraking() }
        binding.btnNavSimHarshAccel.setOnClickListener { VisteonNavigationBridge.simTriggerHarshAcceleration() }
        binding.btnNavSimStopGo.setOnClickListener { VisteonNavigationBridge.simTriggerStopAndGo() }
        binding.btnNavSimGpsLoss.setOnClickListener { VisteonNavigationBridge.simTriggerGpsLossAndRecovery() }
        binding.btnNavSimNormal.setOnClickListener { VisteonNavigationBridge.simReturnToNormalDriving() }
        binding.btnNavSimResetScenarios.setOnClickListener { VisteonNavigationBridge.simResetAllScenarios() }
        binding.btnNavDiagVerifyVehicleLoop.setOnClickListener {
            val ok = VisteonCommCoordinator.runVehicleTelemetryLoopbackVerification()
            Toast.makeText(context, "Vehicle Loopback: ${if (ok) "PASS" else "FAIL"}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        registerBluetoothReceiverSafely()
        VisteonCommCoordinator.refreshEnvironmentStatus()
    }

    override fun onResume(owner: LifecycleOwner) {
        VisteonCommCoordinator.refreshEnvironmentStatus()
        VisteonMediaManager.onNotificationAccessChanged()
        VisteonNotificationManager.onAccessOrEnvironmentChanged()
    }

    override fun onStop(owner: LifecycleOwner) {
        unregisterBluetoothReceiverSafely()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        observeJob?.cancel()
        observeJob = null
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
        binding.btnLoopReservedMedia.setOnClickListener { dispatchLoopCmd("CALL_ANSWER") }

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

        binding.btnRunFullIntegrationVerify.setOnClickListener {
            val report = VisteonCommCoordinator.runConsolidatedIntegrationVerification()
            Toast.makeText(
                context,
                "Full Integration Verify: ${if (report.overallPassed) "PASS" else "FAIL"}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun setupMediaDiagnosticsControls() {
        binding.btnNotificationAccessSettings.setOnClickListener {
            runCatching {
                context.startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
            }.onFailure {
                Toast.makeText(context, "Unable to open Notification Access settings", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnMediaRefresh.setOnClickListener {
            VisteonMediaManager.refreshActiveSessions()
        }

        binding.btnMediaPrev.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_PREV)
        }

        binding.btnMediaPlayPause.setOnClickListener {
            val state = VisteonCommCoordinator.uiState.value.mediaState.playbackState
            val cmd = if (state == MediaPlaybackState.PLAYING || state == MediaPlaybackState.BUFFERING) {
                BleCommandName.MEDIA_PAUSE
            } else {
                BleCommandName.MEDIA_PLAY
            }
            VisteonCommCoordinator.runLoopbackCommand(cmd)
        }

        binding.btnMediaNext.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_NEXT)
        }

        binding.btnMediaVolDown.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_VOLUME_DOWN)
        }

        binding.btnMediaVolUp.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_VOLUME_UP)
        }

        binding.btnVerifyMediaProtocol.setOnClickListener {
            val passed = VisteonCommCoordinator.runMediaAndArtworkLoopbackVerification()
            Toast.makeText(
                context,
                "Media & Artwork Loopback: ${if (passed) "PASS" else "FAIL"}",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.seekBarMedia.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val duration = VisteonCommCoordinator.uiState.value.mediaState.durationMs ?: 0L
                if (duration > 0L) {
                    val targetMs = (duration * progress) / 1000L
                    binding.tvMediaPlaybackPosition.text =
                        "Seeking: ${formatDurationMs(targetMs)} / ${formatDurationMs(duration)}"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingSeekBar = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingSeekBar = false
                val duration = VisteonCommCoordinator.uiState.value.mediaState.durationMs ?: return
                if (duration <= 0L || seekBar == null) return
                val targetMs = (duration * seekBar.progress) / 1000L
                VisteonCommCoordinator.runLoopbackCommand(
                    BleCommandName.MEDIA_SEEK,
                    mapOf("pos_ms" to targetMs.toString())
                )
            }
        })
    }

    private fun observeCommState() {
        observeJob?.cancel()
        observeJob = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonCommCoordinator.uiState.collect { ui ->
                        renderState(ui)
                    }
                }
                launch {
                    VisteonMediaManager.activeArtworkPreview.collect { bitmap ->
                        if (bitmap != null && !bitmap.isRecycled) {
                            binding.ivMediaArtwork.setImageBitmap(bitmap)
                        } else {
                            binding.ivMediaArtwork.setImageDrawable(null)
                        }
                    }
                }
                launch {
                    VisteonNavigationBridge.navigationState.collect { navState ->
                        renderNavDiagnosticsPanel(navState)
                    }
                }
                launch {
                    VisteonNavigationBridge.simulationSnapshot.collect { simSnapshot ->
                        renderVehicleTelemetryPanel(VisteonCommCoordinator.uiState.value, simSnapshot)
                    }
                }
                launch {
                    VisteonAppPreferences.settings.collect { appSettings ->
                        isUpdatingNavDevUi = true
                        try {
                            if (binding.switchDevSimulateNav.isChecked != appSettings.simulateNavigationEnabled) {
                                binding.switchDevSimulateNav.isChecked = appSettings.simulateNavigationEnabled
                            }
                        } finally {
                            isUpdatingNavDevUi = false
                        }
                    }
                }
                launch {
                    VisteonCommCoordinator.uiState
                        .map { it.mediaState }
                        .distinctUntilChanged()
                        .collectLatest { ms ->
                            renderMediaPlaybackProgress(ms)
                            if (ms.isSessionActive && ms.playbackState == MediaPlaybackState.PLAYING) {
                                while (isActive) {
                                    delay(1000L)
                                    renderMediaPlaybackProgress(VisteonCommCoordinator.uiState.value.mediaState)
                                }
                            }
                        }
                }
            }
        }
    }

    private fun renderNavDiagnosticsPanel(nav: VisteonNavigationState) {
        binding.tvNavDiagActiveBadge.text = if (nav.isNavigating) "Navigation Active" else "Navigation Inactive"
        binding.tvNavDiagActiveBadge.setTextColor(
            Color.parseColor(if (nav.isNavigating) "#22C55E" else "#94A3B8")
        )
        binding.tvNavDiagModeBadge.text = when {
            nav.isNavigating && nav.isSimulated -> "Simulated GPS"
            nav.isNavigating -> "Real GPS"
            else -> "Standby"
        }

        val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        val lanesDesc = nav.laneGuidance?.takeIf { it.isNotEmpty() }?.joinToString(" ") { lane ->
            val arrows = lane.indications.joinToString("/")
            val recommended = lane.active == true || (lane.active == null && lane.valid == true)
            if (recommended) "[$arrows*]" else "($arrows)"
        } ?: "--"
        val gpsDesc = if (nav.currentLatitude != null && nav.currentLongitude != null) {
            String.format(Locale.US, "%.5f, %.5f", nav.currentLatitude, nav.currentLongitude)
        } else "--"
        val speedDesc = nav.currentSpeedKmh?.let { String.format(Locale.US, "%.1f km/h", it) } ?: "--"
        val bearingDesc = nav.currentBearing?.let { String.format(Locale.US, "%.0f°", it) } ?: "--"

        binding.tvNavDiagDetails.text = buildString {
            appendLine("Instruction:  ${nav.instructionText ?: "--"}")
            appendLine("Maneuver:     ${nav.maneuverTypeRaw ?: nav.maneuverType?.name ?: "--"} / ${nav.maneuverModifierRaw ?: nav.maneuverModifier?.name ?: "--"}")
            appendLine("Current Road: ${nav.upcomingStreetName ?: "--"}")
            appendLine("Next Step:    ${nav.formattedStepDistance ?: "--"} (${nav.stepDistanceRemainingMeters?.let { String.format(Locale.US, "%.0f m", it) } ?: "--"})")
            appendLine("Remaining:    ${nav.formattedRouteDistance ?: "--"} | ${nav.formattedRouteDuration ?: "--"}")
            appendLine("ETA:          ${nav.formattedEstimatedArrivalTime ?: "--"}")
            appendLine("Destination:  ${nav.destinationName ?: "--"}")
            appendLine("Roundabout:   ${nav.roundaboutExitNumber?.let { "Exit $it" } ?: "--"} | Lanes: $lanesDesc")
            appendLine("Flags:        Rerouting=${nav.isRerouting} | Arrived=${nav.hasArrived} | Muted=${nav.isVoiceMuted ?: "--"}")
            appendLine("GPS / Motion: $gpsDesc | $speedDesc | Brg $bearingDesc")
            append("Updated:      ${timeFmt.format(Date(nav.timestampMs))}")
        }
        binding.btnNavDiagSimOffRoute.isEnabled = nav.isNavigating && nav.isSimulated
        val currentUi = VisteonCommCoordinator.uiState.value
        renderRouteTransferPanel(nav, currentUi)
        renderVehicleTelemetryPanel(currentUi, VisteonNavigationBridge.simulationSnapshot.value)
    }

    private fun renderRouteTransferPanel(nav: VisteonNavigationState, ui: VisteonCommUiState) {
        val rp = ui.routeTransferProgress
        val sid = nav.sessionId ?: rp.sessionId ?: "--"
        val rid = nav.routeId ?: rp.routeId ?: "--"
        val rev = nav.routeRevision.takeIf { it > 0 } ?: rp.revision
        val progressPct = nav.routeProgressFraction?.let { String.format(Locale.US, "%.1f%%", it * 100f) } ?: "--"
        val traveled = nav.routeDistanceTraveledMeters?.let { String.format(Locale.US, "%.0f m", it) } ?: "--"
        val totalDist = (nav.routeTotalDistanceMeters ?: rp.routeDistanceMeters)?.let {
            String.format(Locale.US, "%.0f m", it)
        } ?: "--"
        val loopLine = ui.routeLoopbackSummary ?: "Route loopback: not run"

        binding.tvNavRouteTransferStatus.text = buildString {
            appendLine("Session:  $sid")
            appendLine("Route:    $rid | Rev=$rev | ${rp.encoding} (prec=${rp.precision})")
            appendLine("Geometry: ${rp.totalBytes} B | Chunks=${rp.chunksSent}/${rp.totalChunks} | ${rp.state.name}")
            appendLine("Progress: $progressPct ($traveled / $totalDist)")
            appendLine("Status:   ${rp.message}")
            append("Verify:   $loopLine")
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

        renderRouteTransferPanel(VisteonNavigationBridge.navigationState.value, ui)
        renderVehicleTelemetryPanel(ui, VisteonNavigationBridge.simulationSnapshot.value)
        renderMediaPanel(ui)
        renderNotificationPanel(ui)

        binding.tvCommandLogs.text = if (ui.commandLogs.isEmpty()) "(none)" else ui.commandLogs.asReversed().joinToString("\n")
        binding.tvDiagnosticLogs.text = if (ui.diagnosticLogs.isEmpty()) "(none)" else ui.diagnosticLogs.asReversed().joinToString("\n")

        binding.tvTransportStatsSummary.text = if (isClassic) {
            val c = ui.classicState.counters
            "RFCOMM Stats: TX=${c.txMessages} RX=${c.rxMessages} | Q=${c.queueDepth} Coal/Drop=${c.coalescedOrDroppedTelemetry} Err=${c.txErrors + c.rxErrors + c.malformedFrames} Reconn=${c.reconnectAttempts} | Rte=${ui.routeTransferProgress.chunksSent}/${ui.routeTransferProgress.totalChunks} Art=${ui.artworkTransferProgress.chunksSent}/${ui.artworkTransferProgress.totalChunks} | PingRTT=--"
        } else {
            val b = ui.bleState.counters
            "BLE Stats: TX=${b.txMessages}(${b.txPackets}pkt) RX=${b.rxCommands} | Q=${b.queueDepth} Shed=${b.droppedOrShedOperations} Err=${b.txErrors + b.rxMalformedOrRejected} Reconn=${b.reconnectCount} | Rte=${ui.routeTransferProgress.chunksSent}/${ui.routeTransferProgress.totalChunks} Art=${ui.artworkTransferProgress.chunksSent}/${ui.artworkTransferProgress.totalChunks} | PingRTT=--"
        }
        binding.tvFullIntegrationSummary.text = ui.integrationVerificationSummary ?: "Full Integration Verify: not run"
    }

    private fun renderVehicleTelemetryPanel(ui: VisteonCommUiState, sim: VariableSimulationSnapshot) {
        val vt: VehicleTelemetryState = ui.vehicleTelemetry
        val nav = VisteonNavigationBridge.navigationState.value
        val isSimActive = nav.isNavigating && nav.isSimulated

        isUpdatingNavDevUi = true
        try {
            if (binding.switchDevDashboardTracking.isChecked != ui.dashboardTrackingEnabled) {
                binding.switchDevDashboardTracking.isChecked = ui.dashboardTrackingEnabled
            }
            val desiredSeek = sim.targetSpeedKmh.toInt().coerceIn(0, 120)
            if (!binding.seekNavSimTargetSpeed.isPressed && binding.seekNavSimTargetSpeed.progress != desiredSeek) {
                binding.seekNavSimTargetSpeed.progress = desiredSeek
            }
            val desiredLimitSeek = (sim.simulatedSpeedLimitKmh ?: 0f).toInt().coerceIn(0, 120)
            if (!binding.seekNavSimSpeedLimit.isPressed && binding.seekNavSimSpeedLimit.progress != desiredLimitSeek) {
                binding.seekNavSimSpeedLimit.progress = desiredLimitSeek
            }
        } finally {
            isUpdatingNavDevUi = false
        }

        binding.seekNavSimTargetSpeed.isEnabled = isSimActive
        binding.btnNavSimAuto.isEnabled = isSimActive
        binding.btnNavSimAccel.isEnabled = isSimActive
        binding.btnNavSimBrake.isEnabled = isSimActive
        binding.btnNavSimCruise.isEnabled = isSimActive
        binding.btnNavSimStop.isEnabled = isSimActive
        binding.btnNavSimReset.isEnabled = isSimActive
        binding.seekNavSimSpeedLimit.isEnabled = isSimActive
        binding.btnNavSimOverspeed.isEnabled = isSimActive
        binding.btnNavSimHarshBrake.isEnabled = isSimActive
        binding.btnNavSimHarshAccel.isEnabled = isSimActive
        binding.btnNavSimStopGo.isEnabled = isSimActive
        binding.btnNavSimGpsLoss.isEnabled = isSimActive
        binding.btnNavSimNormal.isEnabled = isSimActive
        binding.btnNavSimResetScenarios.isEnabled = isSimActive

        val coordText = if (vt.latitude != null && vt.longitude != null) {
            String.format(Locale.US, "%.6f, %.6f", vt.latitude, vt.longitude)
        } else {
            "--"
        }
        val spdText = vt.speedKmh?.let { kmh ->
            val mps = vt.speedMps ?: 0f
            String.format(Locale.US, "%.1f km/h (%.2f m/s)", kmh, mps)
        } ?: "--"
        val accelText = vt.longitudinalAccelerationMps2?.let {
            String.format(Locale.US, "%+.2f m/s²", it)
        } ?: "--"
        val accText = vt.horizontalAccuracyMeters?.let { String.format(Locale.US, "±%.1f m", it) } ?: "--"
        val brgText = vt.bearingDegrees?.let { String.format(Locale.US, "%.0f°", it) } ?: "--"
        val freshnessText = when (vt.status) {
            VehicleTelemetryStatus.ACTIVE -> "ACTIVE (${vt.sampleAgeMs ?: 0L} ms)"
            else -> vt.status.name
        }
        val loopLine = ui.vehicleLoopbackSummary ?: "Vehicle loopback: not run"

        val slimDesc = nav.speedLimitKmh?.let { String.format(Locale.US, "%.0f km/h (%s)", it, nav.speedLimitSource.wireValue) }
            ?: "UNKNOWN (${nav.speedLimitSource.wireValue})"

        binding.tvNavVehicleTelemetryStatus.text = buildString {
            appendLine("Source: ${vt.locationSource.name} | Mode: ${vt.trackingMode.name}")
            appendLine("Status: $freshnessText | Acc: $accText | Moving: ${vt.isMoving}")
            appendLine("Coords: $coordText | Brg: $brgText")
            appendLine("Motion: Speed $spdText | Accel $accelText")
            appendLine("SpeedLimit: $slimDesc | Scenario: ${sim.activeScenario.displayName}")
            append("Verify: $loopLine")
        }

        binding.tvNavSimSpeedLimitLabel.text = if (isSimActive) {
            sim.simulatedSpeedLimitKmh?.let { lim ->
                String.format(Locale.US, "Simulated Speed Limit: %.0f km/h (SIMULATED)", lim)
            } ?: "Simulated Speed Limit: UNKNOWN (<20 = disabled)"
        } else {
            "Simulated Speed Limit: Available only during active Developer simulation"
        }

        binding.tvNavSimTargetLabel.text = if (isSimActive) {
            String.format(
                Locale.US,
                "Sim: %s (%s) | Target: %.0f km/h",
                sim.phaseLabel,
                sim.mode.displayName,
                sim.targetSpeedKmh
            )
        } else {
            "Simulator: Enable 'Simulate Route Guidance' and start navigation"
        }

        binding.tvNavVehicleJsonPreview.text = ui.latestOutgoingVehicleJson
            ?: "veh_state JSON: (no vehicle payload encoded yet)"
    }

    private fun renderMediaPanel(ui: VisteonCommUiState) {
        val ms = ui.mediaState
        val accessGranted = ms.hasNotificationAccess
        binding.tvMediaAccessStatus.text = "Notification Access: ${if (accessGranted) "GRANTED" else "DENIED"}"
        binding.tvMediaAccessStatus.setTextColor(
            Color.parseColor(if (accessGranted) "#2E7D32" else "#C62828")
        )
        binding.btnNotificationAccessSettings.text = if (accessGranted) "Settings" else "Grant Access"

        val sessionLabel = ms.appName ?: ms.sourcePackage ?: "None"
        binding.tvMediaAppSession.text =
            "Session: $sessionLabel (${if (ms.isSessionActive) "ACTIVE" else "INACTIVE"})"

        val trackTitle = ms.title?.takeIf { it.isNotBlank() } ?: "No active media track"
        val artistAlbum = listOfNotNull(
            ms.artist?.takeIf { it.isNotBlank() },
            ms.album?.takeIf { it.isNotBlank() }
        ).joinToString(" • ")
        binding.tvMediaMetadata.text = if (artistAlbum.isNotBlank()) {
            "$trackTitle\n$artistAlbum"
        } else {
            trackTitle
        }

        val art = ui.artworkTransferProgress
        val artChunks = if (art.totalChunks > 0) " (${art.chunksSent}/${art.totalChunks}, ${art.totalBytes} B)" else ""
        binding.tvArtworkStatus.text = "Artwork: ${art.state.name}$artChunks — ${art.message}"
        binding.tvArtworkStatus.setTextColor(
            when (art.state) {
                ArtworkTransferState.COMPLETE -> Color.parseColor("#2E7D32")
                ArtworkTransferState.ERROR -> Color.parseColor("#C62828")
                ArtworkTransferState.CANCELED -> Color.parseColor("#EF6C00")
                else -> Color.parseColor("#555555")
            }
        )

        renderMediaPlaybackProgress(ms)

        val isPlaying = ms.playbackState == MediaPlaybackState.PLAYING ||
            ms.playbackState == MediaPlaybackState.BUFFERING
        binding.btnMediaPlayPause.text = if (isPlaying) "Pause" else "Play"
        binding.btnMediaPlayPause.isEnabled = ms.isSessionActive &&
            (if (isPlaying) ms.supportedActions.canPause else ms.supportedActions.canPlay)
        binding.btnMediaPrev.isEnabled = ms.isSessionActive && ms.supportedActions.canPrevious
        binding.btnMediaNext.isEnabled = ms.isSessionActive && ms.supportedActions.canNext

        binding.tvMediaVolume.text = "Media Vol: ${ms.currentVolume} / ${ms.maxVolume}"
        binding.tvMediaLoopbackSummary.text = ui.mediaLoopbackSummary ?: "Loopback: not run"
        binding.tvLatestMediaJson.text = ui.latestOutgoingMediaJson ?: "No media_state sent yet."
    }

    private fun renderMediaPlaybackProgress(ms: VisteonMediaState) {
        if (isTrackingSeekBar) return
        val durMs = if (ms.isSessionActive) (ms.durationMs ?: 0L).coerceAtLeast(0L) else 0L
        val posMs = ms.computeCurrentPositionMs(SystemClock.elapsedRealtime())
        binding.tvMediaPlaybackPosition.text =
            "State: ${ms.playbackState.name} | ${formatDurationMs(posMs)} / ${formatDurationMs(durMs)}"
        binding.seekBarMedia.isEnabled = ms.isSessionActive && ms.supportedActions.canSeek && durMs > 0L
        binding.seekBarMedia.progress = if (durMs > 0L) {
            ((posMs.coerceIn(0L, durMs) * 1000L) / durMs).toInt()
        } else {
            0
        }
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val minutes = totalSec / 60L
        val seconds = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun setupNotificationDiagnosticsControls() {
        binding.btnNotifAccessSettings.setOnClickListener {
            runCatching {
                context.startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
            }.onFailure {
                Toast.makeText(context, "Unable to open Notification Access settings", Toast.LENGTH_SHORT).show()
            }
        }

        binding.cbNotifSms.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingNotifUi) VisteonNotificationManager.updatePreferences { it.copy(smsEnabled = checked) }
        }
        binding.cbNotifWhatsApp.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingNotifUi) VisteonNotificationManager.updatePreferences { it.copy(whatsappEnabled = checked) }
        }
        binding.cbNotifInstagram.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingNotifUi) VisteonNotificationManager.updatePreferences { it.copy(instagramEnabled = checked) }
        }
        binding.cbNotifInternetCalls.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingNotifUi) VisteonNotificationManager.updatePreferences { it.copy(internetCallsEnabled = checked) }
        }
        binding.cbNotifHistoryEnabled.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingNotifUi) VisteonNotificationManager.updatePreferences { it.copy(historyEnabled = checked) }
        }

        binding.rgNotifPrivacy.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingNotifUi) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                binding.rbPrivacySender.id -> NotificationPrivacyMode.SENDER_ONLY
                binding.rbPrivacyApp.id -> NotificationPrivacyMode.APP_ONLY
                else -> NotificationPrivacyMode.SENDER_AND_PREVIEW
            }
            VisteonNotificationManager.updatePreferences { it.copy(privacyMode = mode) }
        }

        binding.rgNotifDuration.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingNotifUi) return@setOnCheckedChangeListener
            val sec = when (checkedId) {
                binding.rbDuration3s.id -> 3
                binding.rbDuration10s.id -> 10
                else -> 5
            }
            VisteonNotificationManager.updatePreferences { it.copy(popupDurationSec = sec) }
        }

        binding.rgNotifSound.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingNotifUi) return@setOnCheckedChangeListener
            val sound = when (checkedId) {
                binding.rbSoundSilent.id -> NotificationSoundMode.SILENT_DASHBOARD
                else -> NotificationSoundMode.ORIGINAL_APP_SOUND
            }
            VisteonNotificationManager.updatePreferences { it.copy(soundMode = sound) }
        }

        binding.btnNotifDismissLocal.setOnClickListener {
            VisteonNotificationManager.dismissCurrentFromDashboard()
        }
        binding.btnNotifClearHistory.setOnClickListener {
            VisteonNotificationManager.clearHistory()
        }

        if (!BuildConfig.DEBUG) {
            binding.layoutNotifDebugSim.visibility = View.GONE
            return
        }
        binding.layoutNotifDebugSim.visibility = View.VISIBLE
        binding.btnSimSms.setOnClickListener {
            VisteonNotificationManager.simulateIncomingMessage(SupportedAppCategory.SMS)
        }
        binding.btnSimWhatsApp.setOnClickListener {
            VisteonNotificationManager.simulateIncomingMessage(SupportedAppCategory.WHATSAPP)
        }
        binding.btnSimInstagram.setOnClickListener {
            VisteonNotificationManager.simulateIncomingMessage(SupportedAppCategory.INSTAGRAM)
        }
        binding.btnSimCall.setOnClickListener {
            VisteonNotificationManager.simulateIncomingCall(SupportedAppCategory.PHONE_CALL)
        }
        binding.btnSimEndCall.setOnClickListener {
            VisteonNotificationManager.simulateCallEnd()
        }
        binding.btnVerifyNotifLoop.setOnClickListener {
            val passed = VisteonCommCoordinator.runNotificationLoopbackVerification()
            Toast.makeText(
                context,
                "Notification Loopback: ${if (passed) "PASS" else "FAIL"}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun renderNotificationPanel(ui: VisteonCommUiState) {
        val ns = ui.notificationState
        val prefs = ns.preferences
        val accessGranted = ns.hasNotificationAccess
        val ringerText = if (ns.isPhoneSilentOrDnd) "SILENT/DND" else "NORMAL"
        binding.tvNotifAccessStatus.text =
            "Access: ${if (accessGranted) "GRANTED" else "DENIED"} | Phone Sound: $ringerText"
        binding.tvNotifAccessStatus.setTextColor(
            Color.parseColor(if (accessGranted) "#2E7D32" else "#C62828")
        )
        binding.btnNotifAccessSettings.text = if (accessGranted) "Settings" else "Grant Access"

        isUpdatingNotifUi = true
        try {
            if (binding.cbNotifSms.isChecked != prefs.smsEnabled) binding.cbNotifSms.isChecked = prefs.smsEnabled
            if (binding.cbNotifWhatsApp.isChecked != prefs.whatsappEnabled) binding.cbNotifWhatsApp.isChecked = prefs.whatsappEnabled
            if (binding.cbNotifInstagram.isChecked != prefs.instagramEnabled) binding.cbNotifInstagram.isChecked = prefs.instagramEnabled
            if (binding.cbNotifInternetCalls.isChecked != prefs.internetCallsEnabled) binding.cbNotifInternetCalls.isChecked = prefs.internetCallsEnabled
            if (binding.cbNotifHistoryEnabled.isChecked != prefs.historyEnabled) binding.cbNotifHistoryEnabled.isChecked = prefs.historyEnabled

            val targetPrivacyId = when (prefs.privacyMode) {
                NotificationPrivacyMode.SENDER_ONLY -> binding.rbPrivacySender.id
                NotificationPrivacyMode.APP_ONLY -> binding.rbPrivacyApp.id
                NotificationPrivacyMode.SENDER_AND_PREVIEW -> binding.rbPrivacyFull.id
            }
            if (binding.rgNotifPrivacy.checkedRadioButtonId != targetPrivacyId) {
                binding.rgNotifPrivacy.check(targetPrivacyId)
            }

            val targetDurId = when (prefs.popupDurationSec) {
                3 -> binding.rbDuration3s.id
                10 -> binding.rbDuration10s.id
                else -> binding.rbDuration5s.id
            }
            if (binding.rgNotifDuration.checkedRadioButtonId != targetDurId) {
                binding.rgNotifDuration.check(targetDurId)
            }

            val targetSoundId = when (prefs.soundMode) {
                NotificationSoundMode.SILENT_DASHBOARD -> binding.rbSoundSilent.id
                NotificationSoundMode.ORIGINAL_APP_SOUND -> binding.rbSoundOriginal.id
            }
            if (binding.rgNotifSound.checkedRadioButtonId != targetSoundId) {
                binding.rgNotifSound.check(targetSoundId)
            }
        } finally {
            isUpdatingNotifUi = false
        }

        val call = ns.activeCall
        binding.tvNotifActiveCall.text = if (call == null) {
            "Active Call: None"
        } else {
            val sim = if (call.isSimulated) "[SIM] " else ""
            val who = call.sender ?: call.appName
            "Active Call: $sim$who (${call.callState ?: "RINGING"}) [${call.appName}]"
        }

        val msg = ns.activeMessage
        binding.tvNotifActiveMessage.text = if (msg == null) {
            "Active Message: None"
        } else {
            val sim = if (msg.isSimulated) "[SIM] " else ""
            val body = listOfNotNull(msg.sender, msg.preview).joinToString(": ").ifBlank { prefs.privacyMode.displayName }
            "Active Message: $sim[${msg.appName}] $body"
        }
        binding.btnNotifDismissLocal.isEnabled = (call != null || msg != null)

        binding.tvNotifHistoryList.text = if (!prefs.historyEnabled) {
            "History disabled (RAM buffer cleared)."
        } else if (ns.history.isEmpty()) {
            "History: (empty)"
        } else {
            ns.history.joinToString("\n") { h ->
                val tag = if (h.eventType == NotificationEventType.CALL_ALERT) "CALL" else "MSG"
                val sim = if (h.isSimulated) "[SIM] " else ""
                val info = listOfNotNull(h.sender, h.preview).joinToString(": ").ifBlank { prefs.privacyMode.displayName }
                "• $sim[$tag:${h.appName}] $info"
            }
        }

        if (BuildConfig.DEBUG) {
            binding.tvNotifLoopbackSummary.text = ui.notificationLoopbackSummary ?: "Notif loopback: not run"
            binding.tvLatestNotifJson.text = ui.latestOutgoingNotificationJson ?: "No notification payload sent yet."
        }
    }

    private fun renderClassicPanel(ui: VisteonCommUiState) {
        val cs = ui.classicState
        val showBt = currentCategory == DeveloperDiagnosticsCategory.ALL || currentCategory == DeveloperDiagnosticsCategory.BLUETOOTH
        binding.cardClassicDevices.visibility = if (showBt) View.VISIBLE else View.GONE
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
        val showBt = currentCategory == DeveloperDiagnosticsCategory.ALL || currentCategory == DeveloperDiagnosticsCategory.BLUETOOTH
        binding.cardClassicDevices.visibility = View.GONE
        binding.cardBleDevices.visibility = if (showBt) View.VISIBLE else View.GONE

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
