package org.maplibre.navigation.android.example.visteon.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.FragmentVisteonHomeBinding
import org.maplibre.navigation.android.example.visteon.ble.BleCommandName
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.UserBluetoothStatus
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommUiState
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.media.MediaAppLabelResolver
import org.maplibre.navigation.android.example.visteon.media.MediaPlaybackState
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaManager
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import org.maplibre.navigation.android.example.visteon.notifications.NotificationEventType
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPresentationHelper
import org.maplibre.navigation.android.example.visteon.notifications.SupportedAppCategory
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationState
import java.util.Locale

class VisteonHomeFragment : Fragment() {

    private var _binding: FragmentVisteonHomeBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVisteonHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnHomeBellShortcut.setOnClickListener {
            (activity as? VisteonMainActivity)?.selectTab(VisteonPrimaryTab.NOTIFICATIONS)
        }
        binding.cardHomeBluetooth.setOnClickListener {
            (activity as? VisteonMainActivity)?.openConnectionScreen()
        }
        binding.btnHomeStartOrResumeNav.setOnClickListener {
            if (!VisteonNavigationBridge.resumeActiveNavigation(requireContext())) {
                (activity as? VisteonMainActivity)?.selectTab(VisteonPrimaryTab.NAVIGATION)
            }
        }
        binding.cardHomeNowPlaying.setOnClickListener {
            val ms = VisteonCommCoordinator.uiState.value.mediaState
            if (!ms.hasNotificationAccess) {
                startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
            } else {
                (activity as? VisteonMainActivity)?.selectTab(VisteonPrimaryTab.MUSIC)
            }
        }
        binding.cardHomeNotification.setOnClickListener {
            (activity as? VisteonMainActivity)?.selectTab(VisteonPrimaryTab.NOTIFICATIONS)
        }

        binding.btnHomeMediaPrev.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_PREV)
        }
        binding.btnHomeMediaNext.setOnClickListener {
            VisteonCommCoordinator.runLoopbackCommand(BleCommandName.MEDIA_NEXT)
        }
        binding.btnHomeMediaPlayPause.setOnClickListener {
            val st = VisteonCommCoordinator.uiState.value.mediaState.playbackState
            val cmd = if (st == MediaPlaybackState.PLAYING || st == MediaPlaybackState.BUFFERING) {
                BleCommandName.MEDIA_PAUSE
            } else {
                BleCommandName.MEDIA_PLAY
            }
            VisteonCommCoordinator.runLoopbackCommand(cmd)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonCommCoordinator.uiState.collect { ui ->
                        renderBluetooth(ui)
                    }
                }
                launch {
                    VisteonNavigationBridge.navigationState.collect { nav ->
                        if (nav.isNavigating && VisteonNavigationBridge.hasActiveNavigationSession()) {
                            binding.tvHomeNavTitle.text = nav.destinationName ?: "Active Navigation"
                            val summary = listOfNotNull(nav.formattedRouteDistance, nav.formattedRouteDuration).joinToString(" • ")
                            binding.tvHomeNavSubtitle.text = if (summary.isNotBlank()) {
                                "$summary${nav.formattedEstimatedArrivalTime?.let { " • ETA $it" } ?: ""}"
                            } else "Trip in progress"
                            binding.btnHomeStartOrResumeNav.text = "Resume Navigation"
                        } else {
                            binding.tvHomeNavTitle.text = "Navigate to a destination"
                            binding.tvHomeNavSubtitle.text = "Search destination or tap map"
                            binding.btnHomeStartOrResumeNav.text = "Start Navigation"
                        }
                    }
                }
                launch {
                    VisteonMediaManager.activeArtworkPreview.collect { bmp ->
                        if (bmp != null && !bmp.isRecycled) {
                            binding.ivHomeAlbumArt.setImageBitmap(bmp)
                            binding.ivHomeAlbumArt.imageTintList = null
                        } else {
                            binding.ivHomeAlbumArt.setImageResource(R.drawable.ic_visteon_music)
                            binding.ivHomeAlbumArt.imageTintList = ColorStateList.valueOf(
                                ContextCompat.getColor(requireContext(), R.color.visteon_text_muted)
                            )
                        }
                    }
                }
                launch {
                    VisteonCommCoordinator.uiState
                        .map { it.mediaState }
                        .distinctUntilChanged()
                        .collectLatest { ms ->
                            renderMedia(ms)
                            if (ms.isSessionActive && ms.playbackState == MediaPlaybackState.PLAYING) {
                                while (isActive) {
                                    delay(1000L)
                                    renderMedia(VisteonCommCoordinator.uiState.value.mediaState)
                                }
                            }
                        }
                }
                launch {
                    VisteonNotificationManager.state.collect { ns ->
                        renderNotification(ns)
                    }
                }
            }
        }
    }

    private fun renderBluetooth(ui: VisteonCommUiState) {
        val summary = VisteonCommCoordinator.resolveUserConnectionSummary(ui)
        val dotRes = when (summary.status) {
            UserBluetoothStatus.CONNECTED -> R.color.visteon_status_green
            UserBluetoothStatus.CONNECTING -> R.color.visteon_status_amber
            UserBluetoothStatus.PERMISSIONS_REQUIRED -> R.color.visteon_danger_red
            UserBluetoothStatus.BLUETOOTH_OFF,
            UserBluetoothStatus.UNAVAILABLE,
            UserBluetoothStatus.DISCONNECTED -> R.color.visteon_text_muted
        }
        binding.viewHomeBtDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(requireContext(), dotRes))
        binding.tvHomeBtStatus.text = summary.statusText
        binding.tvHomeBtDeviceName.text = summary.detailText
    }

    private fun renderMedia(ms: VisteonMediaState) {
        val isPlaying = ms.playbackState == MediaPlaybackState.PLAYING || ms.playbackState == MediaPlaybackState.BUFFERING
        binding.btnHomeMediaPlayPause.setImageResource(
            if (isPlaying) R.drawable.ic_visteon_pause else R.drawable.ic_visteon_play
        )
        binding.btnHomeMediaPlayPause.isEnabled = ms.isSessionActive &&
            (if (isPlaying) ms.supportedActions.canPause else ms.supportedActions.canPlay)
        binding.btnHomeMediaPrev.isEnabled = ms.isSessionActive && ms.supportedActions.canPrevious
        binding.btnHomeMediaNext.isEnabled = ms.isSessionActive && ms.supportedActions.canNext

        if (!ms.hasNotificationAccess) {
            binding.tvHomeTrackTitle.text = "Notification access required"
            binding.tvHomeTrackArtist.text = "Tap to grant permission"
            binding.pbHomeMediaProgress.progress = 0
            binding.tvHomeMediaTime.text = "0:00 / 0:00"
            return
        }
        if (!ms.isSessionActive) {
            binding.tvHomeTrackTitle.text = "No music playing"
            binding.tvHomeTrackArtist.text = "Play music to get started"
            binding.pbHomeMediaProgress.progress = 0
            binding.tvHomeMediaTime.text = "0:00 / 0:00"
            return
        }

        binding.tvHomeTrackTitle.text = ms.title?.takeIf { it.isNotBlank() } ?: "Playing Audio"
        val friendlyApp = MediaAppLabelResolver.safeUiAppName(ms.appName, ms.sourcePackage)
        val artistApp = listOfNotNull(
            ms.artist?.takeIf { it.isNotBlank() },
            friendlyApp
        ).joinToString(" • ")
        binding.tvHomeTrackArtist.text = artistApp.ifBlank { "Active Media Session" }

        val pos = ms.computeCurrentPositionMs(SystemClock.elapsedRealtime())
        val dur = (ms.durationMs ?: 0L).coerceAtLeast(0L)
        binding.pbHomeMediaProgress.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        binding.tvHomeMediaTime.text = "${formatTime(pos)} / ${formatTime(dur)}"
    }

    private fun renderNotification(ns: VisteonNotificationState) {
        val latest = ns.primaryActiveAlert() ?: ns.history.firstOrNull()
        binding.viewHomeNotifBadgeDot.visibility =
            if (ns.primaryActiveAlert() != null || ns.history.isNotEmpty()) View.VISIBLE else View.GONE

        if (!ns.hasNotificationAccess) {
            binding.tvHomeNotifHeader.text = "Permission required"
            binding.tvHomeNotifSender.text = "Notification access disabled"
            binding.tvHomeNotifPreview.text = "Tap to enable notifications"
            return
        }
        if (latest == null) {
            binding.tvHomeNotifHeader.text = "No recent notifications"
            binding.tvHomeNotifSender.text = "All caught up"
            binding.tvHomeNotifPreview.text = "SMS, WhatsApp, Instagram & calls appear here"
            binding.ivHomeNotifAppIcon.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(requireContext(), R.color.visteon_accent_purple))
            binding.ivHomeNotifAppIcon.setImageResource(R.drawable.ic_visteon_notif)
            return
        }

        val formattedTime = NotificationPresentationHelper.formatFixedTimestamp(latest.timestampMs)
        val friendlyApp = NotificationPresentationHelper.resolveFriendlyAppName(
            latest.appCategory,
            latest.packageName,
            latest.appName
        )
        val isCall = latest.eventType == NotificationEventType.CALL_ALERT ||
            latest.eventType == NotificationEventType.CALL_UPDATE
        val simTag = if (latest.isSimulated) "[SIM] " else ""
        binding.tvHomeNotifHeader.text = "$simTag$friendlyApp • $formattedTime"
        binding.tvHomeNotifSender.text = latest.sender ?: friendlyApp
        binding.tvHomeNotifPreview.text = NotificationPresentationHelper.formatNotificationBody(
            latest,
            ns.preferences.privacyMode
        )

        val colorRes = when {
            isCall || latest.appCategory == SupportedAppCategory.PHONE_CALL -> R.color.visteon_app_call
            latest.appCategory == SupportedAppCategory.WHATSAPP -> R.color.visteon_app_whatsapp
            latest.appCategory == SupportedAppCategory.INSTAGRAM -> R.color.visteon_app_instagram
            else -> R.color.visteon_app_sms
        }
        binding.ivHomeNotifAppIcon.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(requireContext(), colorRes))
        binding.ivHomeNotifAppIcon.setImageResource(
            if (isCall) R.drawable.ic_visteon_call else R.drawable.ic_visteon_chat
        )
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms.coerceAtLeast(0L)) / 1000L
        return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
