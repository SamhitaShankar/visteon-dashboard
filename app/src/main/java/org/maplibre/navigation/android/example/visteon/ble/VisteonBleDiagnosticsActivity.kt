package org.maplibre.navigation.android.example.visteon.ble

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.maplibre.navigation.android.example.databinding.ActivityVisteonBleDiagnosticsBinding
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.ui.VisteonSystemBars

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
        VisteonSystemBars.apply(this)
        binding = ActivityVisteonBleDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val category = intent.getStringExtra(EXTRA_CATEGORY)?.let { raw ->
            runCatching { DeveloperDiagnosticsCategory.valueOf(raw) }.getOrNull()
        } ?: DeveloperDiagnosticsCategory.ALL
        val entryMode = DiagnosticEntryPolicy.resolveEntryMode(
            explicitModeName = intent.getStringExtra(EXTRA_ENTRY_MODE),
            initialCategory = category
        )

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
            onBackRequested = { finish() },
            initialCategory = category,
            entryMode = entryMode
        ).attach()
    }

    override fun onResume() {
        super.onResume()
        VisteonSystemBars.apply(this)
    }

    companion object {
        const val EXTRA_CATEGORY = "extra_developer_diagnostics_category"
        const val EXTRA_ENTRY_MODE = "extra_developer_diagnostics_entry_mode"
    }
}
