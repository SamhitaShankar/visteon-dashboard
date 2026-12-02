package org.maplibre.navigation.android.example.visteon.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.maplibre.android.location.permissions.PermissionsManager
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.databinding.DialogVisteonNotificationPrefsBinding
import org.maplibre.navigation.android.example.databinding.FragmentVisteonSettingsBinding
import org.maplibre.navigation.android.example.visteon.ble.BlePermissionHelper
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.media.VisteonNotificationListenerService
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPrivacyMode
import org.maplibre.navigation.android.example.visteon.notifications.NotificationSoundMode
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppearanceMode

class VisteonSettingsFragment : Fragment() {

    private var _binding: FragmentVisteonSettingsBinding? = null
    private val binding get() = _binding!!
    private var isUpdatingSwitch = false

    private val btPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        VisteonCommCoordinator.refreshEnvironmentStatus()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVisteonSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rowSettingsConnectivity.setOnClickListener {
            (activity as? VisteonMainActivity)?.openConnectionScreen()
        }
        binding.rowSettingsNavigation.setOnClickListener { showNavigationSettingsDialog() }
        binding.rowSettingsNotifications.setOnClickListener { showNotificationSettingsDialog() }
        binding.rowSettingsAppearance.setOnClickListener { showAppearanceDialog() }
        binding.rowSettingsPermissions.setOnClickListener { showPermissionsDialog() }
        binding.rowSettingsAbout.setOnClickListener { showAboutDialog() }

        binding.switchSettingsDeveloperMode.setOnCheckedChangeListener { _, checked ->
            if (!isUpdatingSwitch) {
                VisteonAppPreferences.setDeveloperModeEnabled(checked)
            }
        }
        binding.btnSettingsOpenDevTools.setOnClickListener {
            startActivity(Intent(requireContext(), VisteonDeveloperToolsActivity::class.java))
        }

        binding.tvSettingsAboutSub.text = "v${BuildConfig.VERSION_NAME} • Raspberry Pi 4 Companion"

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonAppPreferences.settings.collect { appSettings ->
                        binding.tvSettingsAppearanceSub.text = appSettings.appearanceMode.displayName
                        isUpdatingSwitch = true
                        try {
                            if (binding.switchSettingsDeveloperMode.isChecked != appSettings.developerModeEnabled) {
                                binding.switchSettingsDeveloperMode.isChecked = appSettings.developerModeEnabled
                            }
                        } finally {
                            isUpdatingSwitch = false
                        }
                        binding.btnSettingsOpenDevTools.visibility =
                            if (appSettings.developerModeEnabled) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    VisteonCommCoordinator.uiState.collect { ui ->
                        val summary = VisteonCommCoordinator.resolveUserConnectionSummary(ui)
                        binding.tvSettingsConnectivitySub.text = when (summary.status) {
                            org.maplibre.navigation.android.example.visteon.comm.UserBluetoothStatus.CONNECTED ->
                                "Connected: ${summary.detailText}"
                            org.maplibre.navigation.android.example.visteon.comm.UserBluetoothStatus.BLUETOOTH_OFF ->
                                "Bluetooth off"
                            org.maplibre.navigation.android.example.visteon.comm.UserBluetoothStatus.PERMISSIONS_REQUIRED ->
                                "Permissions required"
                            org.maplibre.navigation.android.example.visteon.comm.UserBluetoothStatus.CONNECTING ->
                                "Connecting..."
                            else -> "Manage Bluetooth, devices"
                        }
                    }
                }
                launch {
                    VisteonNotificationManager.state.collect { ns ->
                        val p = ns.preferences
                        binding.tvSettingsNotificationsSub.text =
                            "${p.privacyMode.displayName} • ${p.popupDurationSec}s • ${p.soundMode.displayName}"
                    }
                }
            }
        }
    }

    private fun showNavigationSettingsDialog() {
        val nav = VisteonNavigationBridge.navigationState.value
        val mutedText = when {
            !nav.isNavigating -> "No active trip (mute controls activate during turn-by-turn navigation)."
            nav.isVoiceMuted == true -> "Active trip voice guidance: MUTED"
            else -> "Active trip voice guidance: UNMUTED (Android TTS + music ducking)"
        }
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle("Navigation Settings")
            .setMessage(
                "$mutedText\n\nAudio coexistence uses Android transient ducking (AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) while preserving music playback."
            )
            .setNegativeButton("Close", null)

        if (nav.isNavigating) {
            val currentlyMuted = nav.isVoiceMuted == true
            builder.setPositiveButton(if (currentlyMuted) "Unmute Voice" else "Mute Voice") { _, _ ->
                val res = VisteonNavigationBridge.requestMuteChange(!currentlyMuted)
                Toast.makeText(requireContext(), res.message, Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun showNotificationSettingsDialog() {
        val dialogBinding = DialogVisteonNotificationPrefsBinding.inflate(layoutInflater)
        val ns = VisteonNotificationManager.state.value
        val prefs = ns.preferences

        dialogBinding.swPrefSms.isChecked = prefs.smsEnabled
        dialogBinding.swPrefWhatsApp.isChecked = prefs.whatsappEnabled
        dialogBinding.swPrefInstagram.isChecked = prefs.instagramEnabled
        dialogBinding.swPrefInternetCalls.isChecked = prefs.internetCallsEnabled
        dialogBinding.swPrefHistory.isChecked = prefs.historyEnabled

        when (prefs.privacyMode) {
            NotificationPrivacyMode.SENDER_AND_PREVIEW -> dialogBinding.rgPrefPrivacy.check(dialogBinding.rbPrefPrivFull.id)
            NotificationPrivacyMode.SENDER_ONLY -> dialogBinding.rgPrefPrivacy.check(dialogBinding.rbPrefPrivSender.id)
            NotificationPrivacyMode.APP_ONLY -> dialogBinding.rgPrefPrivacy.check(dialogBinding.rbPrefPrivApp.id)
        }
        when (prefs.popupDurationSec) {
            3 -> dialogBinding.rgPrefDuration.check(dialogBinding.rbPrefDur3.id)
            10 -> dialogBinding.rgPrefDuration.check(dialogBinding.rbPrefDur10.id)
            else -> dialogBinding.rgPrefDuration.check(dialogBinding.rbPrefDur5.id)
        }
        when (prefs.soundMode) {
            NotificationSoundMode.ORIGINAL_APP_SOUND -> dialogBinding.rgPrefSound.check(dialogBinding.rbPrefSoundOriginal.id)
            NotificationSoundMode.SILENT_DASHBOARD -> dialogBinding.rgPrefSound.check(dialogBinding.rbPrefSoundSilent.id)
        }

        val syncNow = {
            val privacy = when (dialogBinding.rgPrefPrivacy.checkedRadioButtonId) {
                dialogBinding.rbPrefPrivSender.id -> NotificationPrivacyMode.SENDER_ONLY
                dialogBinding.rbPrefPrivApp.id -> NotificationPrivacyMode.APP_ONLY
                else -> NotificationPrivacyMode.SENDER_AND_PREVIEW
            }
            val duration = when (dialogBinding.rgPrefDuration.checkedRadioButtonId) {
                dialogBinding.rbPrefDur3.id -> 3
                dialogBinding.rbPrefDur10.id -> 10
                else -> 5
            }
            val sound = when (dialogBinding.rgPrefSound.checkedRadioButtonId) {
                dialogBinding.rbPrefSoundSilent.id -> NotificationSoundMode.SILENT_DASHBOARD
                else -> NotificationSoundMode.ORIGINAL_APP_SOUND
            }
            VisteonNotificationManager.updatePreferences {
                it.copy(
                    smsEnabled = dialogBinding.swPrefSms.isChecked,
                    whatsappEnabled = dialogBinding.swPrefWhatsApp.isChecked,
                    instagramEnabled = dialogBinding.swPrefInstagram.isChecked,
                    internetCallsEnabled = dialogBinding.swPrefInternetCalls.isChecked,
                    historyEnabled = dialogBinding.swPrefHistory.isChecked,
                    privacyMode = privacy,
                    popupDurationSec = duration,
                    soundMode = sound
                )
            }
        }

        listOf(
            dialogBinding.swPrefSms,
            dialogBinding.swPrefWhatsApp,
            dialogBinding.swPrefInstagram,
            dialogBinding.swPrefInternetCalls,
            dialogBinding.swPrefHistory
        ).forEach { sw -> sw.setOnCheckedChangeListener { _, _ -> syncNow() } }
        dialogBinding.rgPrefPrivacy.setOnCheckedChangeListener { _, _ -> syncNow() }
        dialogBinding.rgPrefDuration.setOnCheckedChangeListener { _, _ -> syncNow() }
        dialogBinding.rgPrefSound.setOnCheckedChangeListener { _, _ -> syncNow() }
        dialogBinding.btnPrefClearHistory.setOnClickListener {
            VisteonNotificationManager.clearHistory()
            Toast.makeText(requireContext(), "Notification history cleared", Toast.LENGTH_SHORT).show()
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Notification Preferences")
            .setView(dialogBinding.root)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showAppearanceDialog() {
        val modes = VisteonAppearanceMode.entries
        val labels = modes.map { it.displayName }.toTypedArray()
        val currentIdx = modes.indexOf(VisteonAppPreferences.settings.value.appearanceMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Appearance")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                VisteonAppPreferences.setAppearanceMode(modes[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPermissionsDialog() {
        val ctx = requireContext()
        val locGranted = PermissionsManager.areLocationPermissionsGranted(ctx)
        val btGranted = BlePermissionHelper.hasAllCoreBlePermissions(ctx)
        val notifAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx)

        val msg = buildString {
            appendLine("Location: ${if (locGranted) "GRANTED" else "MISSING"}")
            appendLine("Bluetooth: ${if (btGranted) "GRANTED" else "MISSING"}")
            append("Notification Listener (Media + Alerts): ${if (notifAccess) "GRANTED" else "DENIED"}")
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Permissions")
            .setMessage(msg)
            .setPositiveButton("Bluetooth Permissions") { _, _ ->
                btPermLauncher.launch(BlePermissionHelper.requiredBlePermissions())
            }
            .setNeutralButton("Notification Access") { _, _ ->
                startActivity(VisteonNotificationListenerService.createNotificationAccessSettingsIntent())
            }
            .setNegativeButton("App Settings") { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.fromParts("package", ctx.packageName, null))
                )
            }
            .show()
    }

    private fun showAboutDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Visteon Companion")
            .setMessage(
                "Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})\n" +
                    "Navigation: Turn-by-turn guidance and place search\n" +
                    "Dashboard Link: Bluetooth Companion\n" +
                    "Target Hardware: Raspberry Pi 4 Model B"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
