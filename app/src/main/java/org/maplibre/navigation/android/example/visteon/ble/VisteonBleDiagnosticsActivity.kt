package org.maplibre.navigation.android.example.visteon.ble

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.maplibre.navigation.android.example.databinding.ActivityVisteonBleDiagnosticsBinding
import org.maplibre.navigation.android.example.visteon.calls.VisteonCallMonitorManager
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.fuel.VisteonPetrolPumpManager

/**
 * Unified Day 3 Bluetooth Diagnostics screen (Classic RFCOMM primary, BLE GATT alt).
 * Shares layout and logic cleanly via [VisteonBleDiagnosticsController].
 */
class VisteonBleDiagnosticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVisteonBleDiagnosticsBinding

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        VisteonCommCoordinator.refreshEnvironmentStatus()
        if (!BlePermissionHelper.hasAllCoreBlePermissions(this)) {
            Toast.makeText(this, "Bluetooth permissions are required for scan/connect.", Toast.LENGTH_SHORT).show()
        }
    }

    private val callPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        VisteonCallMonitorManager.refreshPermissionsAndRegister()
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        VisteonPetrolPumpManager.refreshLocationReadiness()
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVisteonBleDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, 0)

        VisteonBleDiagnosticsController(
            context = this,
            binding = binding,
            lifecycleOwner = this,
            onRequestPermissions = {
                permissionLauncher.launch(BlePermissionHelper.requiredBlePermissions())
            },
            onRequestBluetoothEnable = {
                try {
                    enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (_: SecurityException) {
                    Toast.makeText(this, "Enable Bluetooth in system settings", Toast.LENGTH_SHORT).show()
                }
            },
            onRequestCallPermissions = {
                callPermissionLauncher.launch(VisteonCallMonitorManager.requiredCallPermissions())
            },
            onRequestLocationPermissions = {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            },
            initialTabIndex = initialTab
        ).attach()
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
    }
}
