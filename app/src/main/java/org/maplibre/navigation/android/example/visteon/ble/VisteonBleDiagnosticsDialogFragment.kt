package org.maplibre.navigation.android.example.visteon.ble

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.DialogFragment
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.ActivityVisteonBleDiagnosticsBinding
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType

/**
 * In-place modal diagnostics overlay hosted by [MapLibreNavigationActivity] so active
 * simulated/GPS navigation, voice guidance, and route progress stay unbroken while
 * inspecting telemetry JSON or running loopback commands.
 */
class VisteonBleDiagnosticsDialogFragment : DialogFragment() {

    private var _binding: ActivityVisteonBleDiagnosticsBinding? = null
    private val binding get() = _binding!!

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        VisteonCommCoordinator.refreshEnvironmentStatus()
        if (!BlePermissionHelper.hasAllCoreBlePermissions(requireContext())) {
            Toast.makeText(
                requireContext(),
                "Bluetooth permissions are required for physical scan/connect.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        VisteonCommCoordinator.refreshEnvironmentStatus()
        if (result.resultCode == Activity.RESULT_OK) {
            if (VisteonCommCoordinator.uiState.value.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
                VisteonCommCoordinator.startClassicDiscovery()
            } else {
                VisteonCommCoordinator.startBleScan()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        // MapLibreNavigationActivity uses a dark theme; wrap with AppTheme (Light) so
        // diagnostics cards, radio buttons, and the X close button stay high-contrast.
        val themedContext = ContextThemeWrapper(requireContext(), R.style.AppTheme)
        val themedInflater = inflater.cloneInContext(themedContext)
        _binding = ActivityVisteonBleDiagnosticsBinding.inflate(themedInflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        isCancelable = true
        dialog?.setCanceledOnTouchOutside(true)

        val controller = VisteonBleDiagnosticsController(
            context = view.context,
            binding = binding,
            lifecycleOwner = viewLifecycleOwner,
            onRequestPermissions = {
                permissionLauncher.launch(BlePermissionHelper.requiredBlePermissions())
            },
            onRequestBluetoothEnable = {
                try {
                    enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (_: SecurityException) {
                    Toast.makeText(requireContext(), "Enable Bluetooth in system settings", Toast.LENGTH_SHORT).show()
                }
            },
            onCloseRequested = {
                dismissAllowingStateLoss()
            }
        )
        controller.attach()
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.let { win ->
            val dm = resources.displayMetrics
            win.setLayout((dm.widthPixels * 0.94f).toInt(), (dm.heightPixels * 0.88f).toInt())
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "VisteonBleDiagnosticsDialog"
    }
}
