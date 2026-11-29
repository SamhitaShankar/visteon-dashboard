package org.maplibre.navigation.android.example.visteon.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.databinding.LayoutVisteonDiagnosticsOverlayBinding
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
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

        lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                VisteonNavigationBridge.navigationState.collect { state ->
                    updateUi(state)
                }
            }
        }
    }

    private fun toggleCollapse() {
        isCollapsed = !isCollapsed
        binding.telemetryContentLayout.visibility = if (isCollapsed) View.GONE else View.VISIBLE
        binding.tvToggleState.text = if (isCollapsed) "EXPAND [+]" else "COLLAPSE [-]"
    }

    private fun updateUi(state: org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState) {
        if (!state.isNavigating) {
            binding.tvStatus.text = "Status: IDLE"
            binding.tvManeuver.text = "Maneuver: --"
            binding.tvStepDistance.text = "Step Dist: --"
            binding.tvStreet.text = "Street: --"
            binding.tvInstruction.text = "Instruction: --"
            binding.tvRemaining.text = "Remaining: --"
            binding.tvEta.text = "ETA: --"
            binding.tvGps.text = "GPS: --"
            binding.tvTimestamp.text = "Updated: ${timeFormat.format(Date(state.timestampMs))}"
            return
        }

        val simText = if (state.isSimulated) " (Simulated)" else " (GPS)"
        binding.tvStatus.text = "Status: ACTIVE$simText"

        val typeText = state.maneuverTypeRaw ?: state.maneuverType?.name ?: "--"
        val modText = state.maneuverModifierRaw ?: state.maneuverModifier?.name ?: "--"
        binding.tvManeuver.text = "Maneuver: $typeText | $modText"

        val stepDist = state.formattedStepDistance ?: "--"
        val stepRaw = state.stepDistanceRemainingMeters?.let { String.format(Locale.US, " (%.1f m)", it) } ?: ""
        binding.tvStepDistance.text = "Step Dist: $stepDist$stepRaw"

        binding.tvStreet.text = "Street: ${state.upcomingStreetName ?: "--"}"
        binding.tvInstruction.text = "Instruction: ${state.instructionText ?: "--"}"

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
}
