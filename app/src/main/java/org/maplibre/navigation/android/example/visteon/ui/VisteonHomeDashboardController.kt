package org.maplibre.navigation.android.example.visteon.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.ValhallaNavigationActivity
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsActivity
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.calls.VisteonCallMonitorManager
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommUiState
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.media.MediaPlaybackState
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaManager
import org.maplibre.navigation.android.example.visteon.phone.VisteonPhoneNotificationsManager
import org.maplibre.navigation.android.example.visteon.sensors.VisteonAnalogSensorManager
import java.util.Locale

/**
 * Pure UI controller for the Light Theme Visteon Companion home screen ([MainActivity]).
 * Reads only live state from existing coordinators/managers without modifying any backend
 * or Bluetooth communication logic.
 */
class VisteonHomeDashboardController(private val activity: AppCompatActivity) {

    private val btnToggleSdkDemos: Button = activity.findViewById(R.id.btnToggleSdkDemos)
    private val layoutSdkDemosSection: LinearLayout = activity.findViewById(R.id.layoutSdkDemosSection)

    private val cardHomeConnection: View = activity.findViewById(R.id.cardHomeConnection)
    private val viewHomeConnDot: View = activity.findViewById(R.id.viewHomeConnDot)
    private val tvHomeConnTitle: TextView = activity.findViewById(R.id.tvHomeConnTitle)
    private val tvHomeConnSubtitle: TextView = activity.findViewById(R.id.tvHomeConnSubtitle)
    private val btnHomeConnect: Button = activity.findViewById(R.id.btnHomeConnect)

    private val btnHomeStartNavigation: View = activity.findViewById(R.id.btnHomeStartNavigation)
    private val tvHomeNavTitle: TextView = activity.findViewById(R.id.tvHomeNavTitle)
    private val tvHomeNavSubtitle: TextView = activity.findViewById(R.id.tvHomeNavSubtitle)

    private val ivHomeAlbumPlaceholder: ImageView = activity.findViewById(R.id.ivHomeAlbumPlaceholder)
    private val ivHomeAlbumArt: ImageView = activity.findViewById(R.id.ivHomeAlbumArt)
    private val tvHomeMediaTitle: TextView = activity.findViewById(R.id.tvHomeMediaTitle)
    private val tvHomeMediaArtist: TextView = activity.findViewById(R.id.tvHomeMediaArtist)
    private val btnHomeMediaPrev: Button = activity.findViewById(R.id.btnHomeMediaPrev)
    private val btnHomeMediaPlayPause: Button = activity.findViewById(R.id.btnHomeMediaPlayPause)
    private val btnHomeMediaNext: Button = activity.findViewById(R.id.btnHomeMediaNext)

    private val btnHomeOpenDiagnostics: View = activity.findViewById(R.id.btnHomeOpenDiagnostics)
    private val btnHomeOpenAlerts: View = activity.findViewById(R.id.btnHomeOpenAlerts)
    private val btnHomeOpenCalls: View = activity.findViewById(R.id.btnHomeOpenCalls)
    private val btnHomeOpenSensors: View = activity.findViewById(R.id.btnHomeOpenSensors)
    private val tvHomeBtSummary: TextView = activity.findViewById(R.id.tvHomeBtSummary)
    private val tvHomeNotifSummary: TextView = activity.findViewById(R.id.tvHomeNotifSummary)
    private val tvHomeCallsSummary: TextView = activity.findViewById(R.id.tvHomeCallsSummary)
    private val tvHomeSensorsSummary: TextView = activity.findViewById(R.id.tvHomeSensorsSummary)

    fun attach() {
        VisteonCommCoordinator.init(activity)
        setupClicks()
        observeState()
    }

    fun onResume() {
        VisteonCommCoordinator.refreshEnvironmentStatus()
    }

    private fun setupClicks() {
        btnToggleSdkDemos.setOnClickListener {
            val showing = layoutSdkDemosSection.visibility == View.VISIBLE
            layoutSdkDemosSection.visibility = if (showing) View.GONE else View.VISIBLE
            btnToggleSdkDemos.text = if (showing) "SDK Demos" else "Hide Demos"
        }

        val openDiagnostics: (Int) -> Unit = { tabIndex ->
            val intent = Intent(activity, VisteonBleDiagnosticsActivity::class.java)
            intent.putExtra(VisteonBleDiagnosticsActivity.EXTRA_INITIAL_TAB, tabIndex)
            activity.startActivity(intent)
        }

        cardHomeConnection.setOnClickListener { openDiagnostics(0) }
        btnHomeConnect.setOnClickListener { openDiagnostics(0) }
        btnHomeOpenDiagnostics.setOnClickListener { openDiagnostics(0) }
        btnHomeOpenAlerts.setOnClickListener { openDiagnostics(1) }
        btnHomeOpenCalls.setOnClickListener { openDiagnostics(2) }
        btnHomeOpenSensors.setOnClickListener { openDiagnostics(3) }

        btnHomeStartNavigation.setOnClickListener {
            activity.startActivity(Intent(activity, ValhallaNavigationActivity::class.java))
        }

        btnHomeMediaPrev.setOnClickListener { VisteonMediaManager.previous() }
        btnHomeMediaNext.setOnClickListener { VisteonMediaManager.next() }
        btnHomeMediaPlayPause.setOnClickListener {
            val state = VisteonCommCoordinator.uiState.value.mediaState.playbackState
            if (state == MediaPlaybackState.PLAYING || state == MediaPlaybackState.BUFFERING) {
                VisteonMediaManager.pause()
            } else {
                VisteonMediaManager.play()
            }
        }
    }

    private fun observeState() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonCommCoordinator.uiState.collect { ui ->
                        renderCommState(ui)
                    }
                }
                launch {
                    VisteonNavigationBridge.navigationState.collect { nav ->
                        if (nav.isNavigating) {
                            tvHomeNavTitle.text = "Navigation Active"
                            tvHomeNavSubtitle.text = nav.destinationName?.let { "Routing to $it" }
                                ?: "Turn-by-turn guidance streaming to display"
                        } else {
                            tvHomeNavTitle.text = "Start Navigation"
                            tvHomeNavSubtitle.text = "Search destinations & stream guidance to display"
                        }
                    }
                }
                launch {
                    VisteonMediaManager.activeArtworkPreview.collect { bmp ->
                        if (bmp != null && !bmp.isRecycled) {
                            ivHomeAlbumArt.setImageBitmap(bmp)
                            ivHomeAlbumPlaceholder.visibility = View.GONE
                        } else {
                            ivHomeAlbumArt.setImageDrawable(null)
                            ivHomeAlbumPlaceholder.visibility = View.VISIBLE
                        }
                    }
                }
                launch {
                    VisteonPhoneNotificationsManager.state.collect { nState ->
                        tvHomeNotifSummary.text = if (nState.hasNotificationAccess) {
                            "${nState.items.size} notification(s)"
                        } else {
                            "Access not enabled"
                        }
                    }
                }
                launch {
                    VisteonCallMonitorManager.state.collect { cState ->
                        tvHomeCallsSummary.text = if (!cState.hasPhoneStatePermission) {
                            "Permission needed"
                        } else if (cState.activeCallerName != null || cState.activePhoneNumber != null) {
                            "${cState.currentStatus.label}: ${cState.activeCallerName ?: cState.activePhoneNumber}"
                        } else {
                            cState.currentStatus.label
                        }
                    }
                }
                launch {
                    VisteonAnalogSensorManager.state.collect { sState ->
                        val battStr = if (sState.battery.hasReading && sState.battery.filteredVoltageV != null) {
                            String.format(Locale.US, "Batt %.1fV (%d%%)", sState.battery.filteredVoltageV, sState.battery.batteryPercent ?: 0)
                        } else {
                            "Batt --"
                        }
                        val fuelStr = if (sState.fuel.hasReading && sState.fuel.fuelPercent != null) {
                            val tag = if (sState.fuel.isLowFuel) " LOW" else ""
                            "Fuel ${sState.fuel.fuelPercent}%$tag"
                        } else {
                            "Fuel --"
                        }
                        tvHomeSensorsSummary.text = if (!sState.battery.hasReading && !sState.fuel.hasReading) {
                            "Awaiting BLE ADC"
                        } else {
                            "$battStr • $fuelStr"
                        }
                    }
                }
            }
        }
    }

    private fun renderCommState(ui: VisteonCommUiState) {
        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
        val isReady = if (isClassic) {
            ui.classicState.connectionState == DashboardConnectionState.READY
        } else {
            ui.bleState.connectionState == BleConnectionState.READY
        }
        val isBusy = if (isClassic) {
            ui.classicState.connectionState in setOf(
                DashboardConnectionState.CONNECTING,
                DashboardConnectionState.RECONNECTING,
                DashboardConnectionState.PAIRING
            )
        } else {
            ui.bleState.connectionState in setOf(
                BleConnectionState.CONNECTING,
                BleConnectionState.RECONNECTING,
                BleConnectionState.DISCOVERING
            )
        }
        val peerName = if (isClassic) ui.classicState.selectedDeviceName else ui.bleState.connectedDeviceName

        when {
            isReady -> {
                viewHomeConnDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#15803D"))
                tvHomeConnTitle.text = "Connected • ${peerName ?: "Raspberry Pi"}"
                tvHomeConnSubtitle.text = "${ui.selectedTransport.displayName} • Streaming live"
                btnHomeConnect.text = "Manage"
            }
            isBusy -> {
                viewHomeConnDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#B45309"))
                tvHomeConnTitle.text = "Connecting to ${peerName ?: "Dashboard"}…"
                tvHomeConnSubtitle.text = ui.selectedTransport.displayName
                btnHomeConnect.text = "Status"
            }
            else -> {
                viewHomeConnDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#94A3B8"))
                tvHomeConnTitle.text = "Dashboard Disconnected"
                tvHomeConnSubtitle.text = "${ui.selectedTransport.displayName} • Tap Connect to pair"
                btnHomeConnect.text = "Connect"
            }
        }

        val authCount = ui.authorizedAddresses.size
        tvHomeBtSummary.text = if (authCount > 0) {
            "$authCount authorized • ${if (isClassic) "RFCOMM" else "BLE"}"
        } else {
            if (isClassic) "Classic RFCOMM" else "BLE GATT"
        }

        val ms = ui.mediaState
        if (ms.isSessionActive && !ms.title.isNullOrBlank()) {
            tvHomeMediaTitle.text = ms.title
            tvHomeMediaArtist.text = listOfNotNull(ms.artist, ms.appName)
                .joinToString(" • ")
                .ifBlank { ms.playbackState.name }
        } else {
            tvHomeMediaTitle.text = "No Active Media"
            tvHomeMediaArtist.text = if (ms.hasNotificationAccess) {
                "Start audio playback on your phone to sync"
            } else {
                "Enable Notification Access in Alerts & Privacy"
            }
        }
        val isPlaying = ms.playbackState == MediaPlaybackState.PLAYING ||
            ms.playbackState == MediaPlaybackState.BUFFERING
        btnHomeMediaPlayPause.text = if (isPlaying) "Pause" else "Play"
        btnHomeMediaPrev.isEnabled = ms.isSessionActive
        btnHomeMediaPlayPause.isEnabled = ms.isSessionActive
        btnHomeMediaNext.isEnabled = ms.isSessionActive

        val ns = ui.notificationState
        tvHomeNotifSummary.text = if (ns.hasNotificationAccess) {
            ns.preferences.privacyMode.displayName
        } else {
            "Access not enabled"
        }
    }
}
