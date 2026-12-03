package org.maplibre.navigation.android.example.visteon.ble

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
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
import org.maplibre.navigation.android.example.visteon.calls.PhoneCallStatus
import org.maplibre.navigation.android.example.visteon.calls.PhoneCallsUiState
import org.maplibre.navigation.android.example.visteon.calls.VisteonCallMonitorManager
import org.maplibre.navigation.android.example.visteon.classic.ClassicDeviceAdapter
import org.maplibre.navigation.android.example.visteon.classic.RfcommVerificationReport
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommUiState
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.fuel.PetrolPumpDiscoveryStatus
import org.maplibre.navigation.android.example.visteon.fuel.PetrolPumpUiState
import org.maplibre.navigation.android.example.visteon.fuel.VisteonPetrolPumpManager
import org.maplibre.navigation.android.example.visteon.media.ArtworkTransferState
import org.maplibre.navigation.android.example.visteon.media.MediaPlaybackState
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaManager
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import org.maplibre.navigation.android.example.visteon.notifications.NotificationEventType
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPrivacyMode
import org.maplibre.navigation.android.example.visteon.notifications.NotificationSoundMode
import org.maplibre.navigation.android.example.visteon.notifications.SupportedAppCategory
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.phone.PhoneNotificationsUiState
import org.maplibre.navigation.android.example.visteon.phone.VisteonPhoneNotificationsManager
import org.maplibre.navigation.android.example.visteon.sensors.AnalogSensorsUiState
import org.maplibre.navigation.android.example.visteon.sensors.BatteryAlertLevel
import org.maplibre.navigation.android.example.visteon.sensors.VisteonAnalogSensorManager
import org.maplibre.navigation.android.example.visteon.ui.NearbyPetrolPumpsAdapter
import org.maplibre.navigation.android.example.visteon.ui.PhoneCallsAdapter
import org.maplibre.navigation.android.example.visteon.ui.PhoneNotificationsAdapter
import java.util.Locale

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
    private val onCloseRequested: (() -> Unit)? = null,
    private val onRequestCallPermissions: (() -> Unit)? = null,
    private val onRequestLocationPermissions: (() -> Unit)? = null,
    private val initialTabIndex: Int = 0
) : DefaultLifecycleObserver {

    private var selectedTabIndex: Int = initialTabIndex.coerceIn(0, 5)
    private lateinit var phoneNotificationsAdapter: PhoneNotificationsAdapter
    private lateinit var phoneCallsAdapter: PhoneCallsAdapter
    private lateinit var petrolPumpsAdapter: NearbyPetrolPumpsAdapter
    private var isTrackingFuelThresholdSeek = false

    private lateinit var bleDeviceAdapter: BleScanDeviceAdapter
    private lateinit var classicPairedAdapter: ClassicDeviceAdapter
    private lateinit var classicDiscoveredAdapter: ClassicDeviceAdapter
    private var receiverRegistered = false
    private var isUpdatingTransportUi = false
    private var isUpdatingNotifUi = false
    private var isTrackingSeekBar = false
    private var observeJob: Job? = null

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
        setupTabs()
        setupDeviceLists()
        setupControls()
        setupDedicatedNotificationsControls()
        setupDedicatedCallsControls()
        setupAnalogSensorsAndFuelControls()
        setupMediaDiagnosticsControls()
        setupNotificationDiagnosticsControls()
        setupDebugLoopbackControls()
        observeCommState()
    }

    private fun setupTabs() {
        binding.tabDiagConnect.setOnClickListener { selectTab(0) }
        binding.tabDiagNotifications.setOnClickListener { selectTab(1) }
        binding.tabDiagCalls.setOnClickListener { selectTab(2) }
        binding.tabDiagSensors.setOnClickListener { selectTab(3) }
        binding.tabDiagMediaAlerts.setOnClickListener { selectTab(4) }
        binding.tabDiagDevLogs.setOnClickListener { selectTab(5) }
        selectTab(selectedTabIndex)
    }

    private fun selectTab(index: Int) {
        selectedTabIndex = index.coerceIn(0, 5)
        binding.tabContainerConnect.visibility = if (selectedTabIndex == 0) View.VISIBLE else View.GONE
        binding.tabContainerPhoneNotifications.visibility = if (selectedTabIndex == 1) View.VISIBLE else View.GONE
        binding.tabContainerPhoneCalls.visibility = if (selectedTabIndex == 2) View.VISIBLE else View.GONE
        binding.tabContainerAnalogSensors.visibility = if (selectedTabIndex == 3) View.VISIBLE else View.GONE
        binding.tabContainerMediaAlerts.visibility = if (selectedTabIndex == 4) View.VISIBLE else View.GONE
        val showDev = selectedTabIndex == 5
        binding.tabContainerDevTop.visibility = if (showDev) View.VISIBLE else View.GONE
        binding.tabContainerDevBottom.visibility = if (showDev) View.VISIBLE else View.GONE

        val tabs = listOf(
            binding.tabDiagConnect,
            binding.tabDiagNotifications,
            binding.tabDiagCalls,
            binding.tabDiagSensors,
            binding.tabDiagMediaAlerts,
            binding.tabDiagDevLogs
        )
        tabs.forEachIndexed { i, tv ->
            val active = i == selectedTabIndex
            tv.setBackgroundResource(if (active) R.drawable.bg_light_tab_selected else R.drawable.bg_light_tab_unselected)
            tv.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#475569"))
        }
        binding.scrollDiagnosticsContent.scrollTo(0, 0)
    }

    private fun setupDedicatedNotificationsControls() {
        phoneNotificationsAdapter = PhoneNotificationsAdapter()
        binding.rvPhoneNotifications.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = phoneNotificationsAdapter
        }
        binding.btnPhoneNotifEnableAccess.setOnClickListener {
            runCatching {
                context.startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
            }.onFailure {
                Toast.makeText(context, "Unable to open Notification Access settings", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnPhoneNotifClear.setOnClickListener {
            VisteonPhoneNotificationsManager.clearDisplayList()
        }
    }

    private fun setupDedicatedCallsControls() {
        phoneCallsAdapter = PhoneCallsAdapter()
        binding.rvPhoneCalls.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = phoneCallsAdapter
        }
        binding.btnGrantCallPermissions.setOnClickListener {
            onRequestCallPermissions?.invoke() ?: Toast.makeText(
                context,
                "Open app permissions in Android Settings to grant Phone/Call Log/Contacts access",
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnClearCallsList.setOnClickListener {
            VisteonCallMonitorManager.clearRecentCallsDisplay()
        }
    }

    private fun setupAnalogSensorsAndFuelControls() {
        petrolPumpsAdapter = NearbyPetrolPumpsAdapter { station ->
            val launched = VisteonPetrolPumpManager.launchGoogleMapsNavigation(context, station)
            if (!launched) {
                Toast.makeText(context, "Unable to launch Google Maps for ${station.name}", Toast.LENGTH_SHORT).show()
            }
        }
        binding.rvNearbyPetrolPumps.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = petrolPumpsAdapter
        }

        binding.seekFuelThreshold.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val pct = (progress + 5).coerceIn(5, 50)
                binding.tvFuelThresholdLabel.text = "Low-Fuel Alert Threshold: $pct%"
                VisteonAnalogSensorManager.setLowFuelThreshold(pct)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isTrackingFuelThresholdSeek = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isTrackingFuelThresholdSeek = false
                seekBar?.let {
                    val pct = (it.progress + 5).coerceIn(5, 50)
                    VisteonAnalogSensorManager.setLowFuelThreshold(pct)
                }
            }
        })

        binding.btnGrantLocationForFuel.setOnClickListener {
            onRequestLocationPermissions?.invoke() ?: Toast.makeText(
                context,
                "Grant Location permission in Android Settings",
                Toast.LENGTH_SHORT
            ).show()
        }
        binding.btnRefreshPetrolPumps.setOnClickListener {
            VisteonPetrolPumpManager.triggerLookupNow(isAutomatic = false)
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
                    VisteonPhoneNotificationsManager.state.collect { notifUi ->
                        renderDedicatedPhoneNotifications(notifUi)
                    }
                }
                launch {
                    VisteonCallMonitorManager.state.collect { callUi ->
                        renderDedicatedPhoneCalls(callUi)
                    }
                }
                launch {
                    VisteonAnalogSensorManager.state.collect { sensorUi ->
                        renderAnalogSensors(sensorUi)
                    }
                }
                launch {
                    VisteonPetrolPumpManager.state.collect { pumpUi ->
                        renderNearbyPetrolPumps(pumpUi)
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

        renderMediaPanel(ui)
        renderNotificationPanel(ui)

        binding.tvCommandLogs.text = if (ui.commandLogs.isEmpty()) "(none)" else ui.commandLogs.asReversed().joinToString("\n")
        binding.tvDiagnosticLogs.text = if (ui.diagnosticLogs.isEmpty()) "(none)" else ui.diagnosticLogs.asReversed().joinToString("\n")
    }

    private fun renderDedicatedPhoneNotifications(state: PhoneNotificationsUiState) {
        val granted = state.hasNotificationAccess
        binding.tvPhoneNotifPermStatus.text = if (granted) {
            "Notification Listener Access: GRANTED (${state.items.size} notifications)"
        } else {
            "Notification Listener Access: NOT GRANTED"
        }
        binding.tvPhoneNotifPermStatus.setTextColor(
            Color.parseColor(if (granted) "#15803D" else "#DC2626")
        )
        phoneNotificationsAdapter.submitList(state.items)
        binding.tvPhoneNotifEmpty.visibility = if (state.items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderDedicatedPhoneCalls(state: PhoneCallsUiState) {
        val pPhone = if (state.hasPhoneStatePermission) "Phone ✓" else "Phone ✗"
        val pLog = if (state.hasCallLogPermission) "Call Log ✓" else "Call Log ✗"
        val pContacts = if (state.hasContactsPermission) "Contacts ✓" else "Contacts ✗"
        binding.tvCallsPermissionStatus.text = "Permissions: $pPhone  |  $pLog  |  $pContacts"
        binding.tvCallsPermissionStatus.setTextColor(
            Color.parseColor(if (state.hasPhoneStatePermission) "#15803D" else "#B45309")
        )

        binding.tvActiveCallStateTitle.text = "Status: ${state.currentStatus.label}"
        binding.tvActiveCallStateTitle.setTextColor(
            Color.parseColor(
                when (state.currentStatus) {
                    PhoneCallStatus.MISSED -> "#DC2626"
                    PhoneCallStatus.ONGOING -> "#15803D"
                    PhoneCallStatus.INCOMING -> "#1565C0"
                    else -> "#0F172A"
                }
            )
        )
        binding.tvActiveCallCallerDetails.text = when (state.currentStatus) {
            PhoneCallStatus.INCOMING, PhoneCallStatus.ONGOING, PhoneCallStatus.MISSED -> {
                val name = state.activeCallerName ?: "Unknown Caller"
                val num = state.activePhoneNumber ?: "Number unavailable / permission required"
                "$name ($num)"
            }
            else -> "Waiting for incoming, ongoing, or missed call events."
        }

        phoneCallsAdapter.submitList(state.recentCalls)
        binding.tvCallsEmpty.visibility = if (state.recentCalls.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderAnalogSensors(state: AnalogSensorsUiState) {
        val batt = state.battery
        binding.tvAnalogBatteryAlertBadge.text = batt.alertLevel.label
        val battColor = when (batt.alertLevel) {
            BatteryAlertLevel.CRITICAL, BatteryAlertLevel.OVERVOLTAGE -> Color.parseColor("#DC2626")
            BatteryAlertLevel.LOW -> Color.parseColor("#B45309")
            BatteryAlertLevel.NORMAL, BatteryAlertLevel.CHARGING -> Color.parseColor("#15803D")
            BatteryAlertLevel.NO_DATA -> Color.parseColor("#64748B")
        }
        binding.tvAnalogBatteryAlertBadge.setTextColor(battColor)
        binding.pbAnalogBattery.progressTintList = ColorStateList.valueOf(battColor)

        if (batt.hasReading && batt.filteredVoltageV != null && batt.batteryPercent != null) {
            binding.tvAnalogBatteryReading.text = String.format(
                Locale.US,
                "%.2f V  |  %d%%",
                batt.filteredVoltageV,
                batt.batteryPercent
            )
            binding.pbAnalogBattery.progress = batt.batteryPercent
            binding.tvAnalogBatteryMeta.text = String.format(
                Locale.US,
                "Raw ADC: %s | ADC Pin: %s V | Samples: %d | Via: %s",
                batt.rawAdc?.toString() ?: "--",
                batt.adcVoltageV?.let { String.format(Locale.US, "%.3f", it) } ?: "--",
                batt.sampleCount,
                state.lastSourceTransport ?: "BLE"
            )
        } else {
            binding.tvAnalogBatteryReading.text = "-- V  |  -- %"
            binding.pbAnalogBattery.progress = 0
            binding.tvAnalogBatteryMeta.text =
                "No reading received yet. Waiting for real Raspberry Pi BLE analog_telemetry (ch1)."
        }

        val fuel = state.fuel
        val fuelColor = when {
            !fuel.hasReading -> Color.parseColor("#64748B")
            fuel.isLowFuel -> Color.parseColor("#DC2626")
            else -> Color.parseColor("#15803D")
        }
        binding.tvAnalogFuelAlertBadge.text = when {
            !fuel.hasReading -> "Awaiting BLE ADC"
            fuel.isLowFuel -> "LOW FUEL (< ${fuel.lowFuelThresholdPercent}%)"
            else -> "Normal"
        }
        binding.tvAnalogFuelAlertBadge.setTextColor(fuelColor)
        binding.pbAnalogFuel.progressTintList = ColorStateList.valueOf(fuelColor)

        if (fuel.hasReading && fuel.fuelPercent != null) {
            binding.tvAnalogFuelReading.text = "${fuel.fuelPercent}%"
            binding.pbAnalogFuel.progress = fuel.fuelPercent
            binding.tvAnalogFuelMeta.text = String.format(
                Locale.US,
                "Raw ADC: %s | Filtered Sender: %s V | Samples: %d",
                fuel.rawAdc?.toString() ?: "--",
                fuel.filteredVoltageV?.let { String.format(Locale.US, "%.3f", it) } ?: "--",
                fuel.sampleCount
            )
        } else {
            binding.tvAnalogFuelReading.text = "-- %"
            binding.pbAnalogFuel.progress = 0
            binding.tvAnalogFuelMeta.text =
                "No reading received yet. Waiting for real Raspberry Pi BLE analog_telemetry (ch2)."
        }

        binding.tvFuelThresholdLabel.text = "Low-Fuel Alert Threshold: ${state.config.lowFuelThresholdPercent}%"
        val expectedSeek = (state.config.lowFuelThresholdPercent - 5).coerceIn(0, 45)
        if (!isTrackingFuelThresholdSeek && binding.seekFuelThreshold.progress != expectedSeek) {
            binding.seekFuelThreshold.progress = expectedSeek
        }
        binding.tvAdcProfileInfo.text = String.format(
            Locale.US,
            "ADC: %s • Battery Divider %.2fx • Fuel %.2fV–%.2fV",
            state.config.adcProfile.displayName,
            state.config.batteryDividerRatio,
            state.config.fuelEmptyVoltageV,
            state.config.fuelFullVoltageV
        )
    }

    private fun renderNearbyPetrolPumps(state: PetrolPumpUiState) {
        val permInfo = if (state.hasLocationPermission) "Location ✓" else "Location ✗"
        val gpsInfo = if (state.isGpsEnabled) "GPS On" else "GPS Off"
        binding.tvPetrolPumpStatus.text = "${state.status.label} ($permInfo | $gpsInfo)" +
            (state.statusDetail?.let { "\n$it" } ?: "")
        binding.tvPetrolPumpStatus.setTextColor(
            Color.parseColor(
                when (state.status) {
                    PetrolPumpDiscoveryStatus.FOUND -> "#15803D"
                    PetrolPumpDiscoveryStatus.PERMISSION_REQUIRED,
                    PetrolPumpDiscoveryStatus.GPS_DISABLED,
                    PetrolPumpDiscoveryStatus.ERROR -> "#DC2626"
                    PetrolPumpDiscoveryStatus.SEARCHING -> "#1565C0"
                    else -> "#475569"
                }
            )
        )
        petrolPumpsAdapter.submitList(state.stations)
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
