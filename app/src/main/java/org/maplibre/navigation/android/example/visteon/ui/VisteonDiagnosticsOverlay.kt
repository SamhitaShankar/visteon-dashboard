package org.maplibre.navigation.android.example.visteon.ui

import android.content.Context
import android.content.ContextWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.BuildConfig
import org.maplibre.navigation.android.example.databinding.LayoutVisteonDiagnosticsOverlayBinding
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsDialogFragment
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.notifications.NotificationEventType
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationManager
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Controller for the Visteon developer diagnostics HUD overlay.
 * Binds directly to [VisteonNavigationBridge.navigationState] flow.
 */
class VisteonDiagnosticsOverlay(
    parent: ViewGroup,
    lifecycleOwner: LifecycleOwner
) {
    private val binding: LayoutVisteonDiagnosticsOverlayBinding =
        LayoutVisteonDiagnosticsOverlayBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            true
        )

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private var isCollapsed = false

    init {
        binding.headerLayout.setOnClickListener {
            toggleCollapse()
        }

        binding.btnSimulateOffRoute.visibility = View.GONE
        binding.btnSimulateOffRoute.setOnClickListener {
            if (BuildConfig.DEBUG) {
                VisteonNavigationBridge.triggerSimulatedOffRoute()
            }
        }

        binding.btnOpenBleDiagnostics.visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
        binding.btnOpenBleDiagnostics.setOnClickListener {
            if (BuildConfig.DEBUG) {
                openInPlaceBleDiagnostics(parent.context, lifecycleOwner)
            }
        }

        // Dynamically align HUD 8-12dp below the navigation instruction banner
        alignBelowInstructionBanner(parent)

        lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonNavigationBridge.navigationState.collect { state ->
                        updateUi(state)
                    }
                }
                launch {
                    VisteonNotificationManager.state.collect { notifState ->
                        updateNotificationPreview(notifState)
                    }
                }
            }
        }
    }

    private fun updateNotificationPreview(notifState: VisteonNotificationState) {
        if (!BuildConfig.DEBUG) {
            binding.tvNotifOverlayPreview.visibility = View.GONE
            return
        }
        val active = notifState.primaryActiveAlert()
        if (active == null) {
            binding.tvNotifOverlayPreview.visibility = View.GONE
            return
        }
        val simTag = if (active.isSimulated) "[SIM] " else ""
        val kind = if (active.eventType == NotificationEventType.CALL_ALERT) "CALL" else "MSG"
        val details = listOfNotNull(active.sender, active.preview).joinToString(": ")
        binding.tvNotifOverlayPreview.visibility = View.VISIBLE
        binding.tvNotifOverlayPreview.text = if (details.isNotBlank()) {
            "$simTag$kind [${active.appName}] $details"
        } else {
            "$simTag$kind [${active.appName}] (${notifState.preferences.privacyMode.displayName})"
        }
    }

    private fun openInPlaceBleDiagnostics(context: Context, lifecycleOwner: LifecycleOwner) {
        val activity = (lifecycleOwner as? FragmentActivity) ?: findFragmentActivity(context) ?: return
        val fm = activity.supportFragmentManager
        if (fm.isStateSaved) return
        if (fm.findFragmentByTag(VisteonBleDiagnosticsDialogFragment.TAG) == null) {
            VisteonBleDiagnosticsDialogFragment().show(fm, VisteonBleDiagnosticsDialogFragment.TAG)
        }
    }

    private fun findFragmentActivity(context: Context): FragmentActivity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is FragmentActivity) return current
            current = current.baseContext
        }
        return current as? FragmentActivity
    }

    private fun toggleCollapse() {
        isCollapsed = !isCollapsed
        binding.telemetryContentLayout.visibility = if (isCollapsed) View.GONE else View.VISIBLE
        binding.tvToggleState.text = if (isCollapsed) "EXPAND [+]" else "COLLAPSE [-]"
    }

    private fun updateUi(state: org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState) {
        val showSimulateOffRoute = BuildConfig.DEBUG && state.isNavigating && state.isSimulated
        binding.btnSimulateOffRoute.visibility = if (showSimulateOffRoute) View.VISIBLE else View.GONE

        if (!state.isNavigating) {
            binding.tvStatus.text = "Status: IDLE"
            binding.tvDestination.text = "Destination: --"
            binding.tvManeuver.text = "Maneuver: --"
            binding.tvStepDistance.text = "Turn Dist: --"
            binding.tvStreet.text = "Current Rd: --"
            binding.tvInstruction.text = "Next Action: --"
            binding.tvRemaining.text = "Remaining: --"
            binding.tvEta.text = "ETA: --"
            binding.tvGps.text = "GPS: --"
            binding.tvTimestamp.text = "Updated: ${timeFormat.format(Date(state.timestampMs))}"
            return
        }

        val simText = if (state.isSimulated) " (Simulated)" else " (GPS)"
        binding.tvStatus.text = "Status: ACTIVE$simText"

        val destName = state.destinationName ?: "--"
        binding.tvDestination.text = "Destination: $destName"

        binding.tvManeuver.text = "Maneuver: ${formatHumanManeuver(state)}"

        val stepDist = state.formattedStepDistance ?: "--"
        val stepRaw = state.stepDistanceRemainingMeters?.let { String.format(Locale.US, " (%.1f m)", it) } ?: ""
        binding.tvStepDistance.text = "Turn Dist: $stepDist$stepRaw"

        binding.tvStreet.text = "Current Rd: ${state.upcomingStreetName ?: "--"}"

        val instruction = state.instructionText ?: ""
        val nextLabel = if (isLikelyStreetName(instruction)) "Next Rd" else "Next Action"
        binding.tvInstruction.text = "$nextLabel: ${if (instruction.isNotEmpty()) instruction else "--"}"

        val remDist = state.formattedRouteDistance ?: "--"
        val remDur = state.formattedRouteDuration ?: "--"
        binding.tvRemaining.text = "Remaining: $remDist | $remDur"

        binding.tvEta.text = "ETA: ${state.formattedEstimatedArrivalTime ?: "--"}"

        val lat = state.currentLatitude?.let { String.format(Locale.US, "%.5f", it) } ?: "--"
        val lon = state.currentLongitude?.let { String.format(Locale.US, "%.5f", it) } ?: "--"
        val spd = state.currentSpeedKmh?.let { String.format(Locale.US, " | %.1f km/h", it) } ?: ""
        binding.tvGps.text = "GPS: $lat, $lon$spd"

        binding.tvTimestamp.text = "Updated: ${timeFormat.format(Date(state.timestampMs))}"
    }

    private fun formatHumanManeuver(state: org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState): String {
        val type = state.maneuverTypeRaw ?: state.maneuverType?.name?.lowercase() ?: return "--"
        val modifier = state.maneuverModifierRaw ?: state.maneuverModifier?.name?.lowercase()

        return when {
            type.contains("arrive", ignoreCase = true) -> "Arrive at destination"
            type.contains("depart", ignoreCase = true) -> "Depart"
            type.contains("roundabout", ignoreCase = true) -> {
                if (modifier != null) "Enter roundabout, $modifier" else "Enter roundabout"
            }
            modifier != null && modifier.isNotBlank() -> {
                val cleanType = if (type.equals("turn", ignoreCase = true)) "Turn" else type.capitalize(Locale.ROOT)
                val cleanMod = modifier.replace("_", " ").lowercase()
                "$cleanType $cleanMod"
            }
            else -> type.capitalize(Locale.ROOT)
        }
    }

    private fun alignBelowInstructionBanner(container: ViewGroup) {
        val rootActivityView = container.rootView
        val instructionView = rootActivityView.findViewById<View>(
            container.resources.getIdentifier("instructionLayout", "id", container.context.packageName)
        ) ?: rootActivityView.findViewById<View>(
            container.resources.getIdentifier("instructionView", "id", container.context.packageName)
        )

        val targetGapPx = (10 * container.resources.displayMetrics.density).toInt()

        val adjustMargin = {
            val bannerBottom = if (instructionView != null && instructionView.height > 0) {
                val loc = IntArray(2)
                instructionView.getLocationOnScreen(loc)
                val containerLoc = IntArray(2)
                container.getLocationOnScreen(containerLoc)
                val relativeBottom = loc[1] + instructionView.height - containerLoc[1]
                relativeBottom.coerceAtLeast(0)
            } else {
                (96 * container.resources.displayMetrics.density).toInt()
            }

            val lp = binding.visteonDiagnosticsCard.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                lp.topMargin = bannerBottom + targetGapPx
                binding.visteonDiagnosticsCard.layoutParams = lp
            }
        }

        instructionView?.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            adjustMargin()
        }
        container.post { adjustMargin() }
    }

    private fun isLikelyStreetName(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase()
        return lower.contains("road") || lower.contains("rd") ||
                lower.contains("street") || lower.contains("st") ||
                lower.contains("avenue") || lower.contains("ave") ||
                lower.contains("highway") || lower.contains("hwy") ||
                lower.contains("lane") || lower.contains("ln") ||
                lower.contains("way") || lower.contains("drive") ||
                lower.contains("dr") || lower.contains("boulevard") ||
                lower.contains("blvd") || lower.contains("salai") ||
                lower.contains("nagar") || lower.contains("expressway")
    }
}
