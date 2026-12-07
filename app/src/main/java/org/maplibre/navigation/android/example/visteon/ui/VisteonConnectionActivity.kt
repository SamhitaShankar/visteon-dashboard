package org.maplibre.navigation.android.example.visteon.ui

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.databinding.ActivityVisteonConnectionBinding
import org.maplibre.navigation.android.example.databinding.ItemVisteonConnectionDeviceBinding
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
import org.maplibre.navigation.android.example.visteon.ble.BlePermissionHelper
import org.maplibre.navigation.android.example.visteon.ble.DeveloperDiagnosticsCategory
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsActivity
import org.maplibre.navigation.android.example.visteon.comm.ConnectionCardMode
import org.maplibre.navigation.android.example.visteon.comm.ConnectionDeviceListItem
import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommCoordinator
import org.maplibre.navigation.android.example.visteon.comm.VisteonCommUiState
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences

/**
 * Simplified user-facing Bluetooth Connection screen (matches approved Day 6A design).
 * Reuses [VisteonCommCoordinator] directly; switching screens preserves connection state.
 */
class VisteonConnectionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVisteonConnectionBinding
    private lateinit var deviceAdapter: ConnectionDeviceListAdapter
    private var receiverRegistered = false

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                VisteonCommCoordinator.onBluetoothAdapterStateChanged(state)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        VisteonCommCoordinator.refreshEnvironmentStatus()
        if (!BlePermissionHelper.hasAllCoreBlePermissions(this)) {
            Toast.makeText(this, "Bluetooth permissions are required to scan and connect.", Toast.LENGTH_SHORT).show()
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        VisteonCommCoordinator.refreshEnvironmentStatus()
        if (result.resultCode == Activity.RESULT_OK) {
            toggleScan()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VisteonSystemBars.apply(this)
        binding = ActivityVisteonConnectionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        VisteonCommCoordinator.init(this)

        binding.btnBackConnection.setOnClickListener { finish() }
        binding.btnOpenBtDevDiag.setOnClickListener {
            startActivity(
                Intent(this, VisteonBleDiagnosticsActivity::class.java)
                    .putExtra(VisteonBleDiagnosticsActivity.EXTRA_CATEGORY, DeveloperDiagnosticsCategory.BLUETOOTH.name)
            )
        }

        deviceAdapter = ConnectionDeviceListAdapter { item ->
            connectToDevice(item.address, item.name)
        }
        binding.rvConnDevices.apply {
            layoutManager = LinearLayoutManager(this@VisteonConnectionActivity)
            adapter = deviceAdapter
        }

        binding.btnConnEnableOrPerm.setOnClickListener {
            val ui = VisteonCommCoordinator.uiState.value
            if (!ui.hasPermissions) {
                permissionLauncher.launch(BlePermissionHelper.requiredBlePermissions())
            } else if (!ui.isBluetoothEnabled) {
                try {
                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (_: SecurityException) {
                    Toast.makeText(this, "Enable Bluetooth in system settings", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnConnScan.setOnClickListener { toggleScan() }
        binding.btnConnRefresh.setOnClickListener { toggleScan() }

        binding.btnConnDisconnect.setOnClickListener {
            VisteonCommCoordinator.disconnectActiveTransport()
        }

        binding.btnConnReconnectOrForget.setOnClickListener {
            val cardState = VisteonCommCoordinator.resolveConnectionCardState(VisteonCommCoordinator.uiState.value)
            val targetAddr = cardState.targetAddress
            when (cardState.mode) {
                ConnectionCardMode.CONNECTED -> if (targetAddr != null) {
                    VisteonCommCoordinator.revokeAuthorization(targetAddr)
                    Toast.makeText(this, "Forgot dashboard authorization", Toast.LENGTH_SHORT).show()
                }
                ConnectionCardMode.FAILED -> if (targetAddr != null) {
                    connectToDevice(targetAddr, cardState.targetName)
                } else {
                    toggleScan()
                }
                else -> toggleScan()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VisteonAppPreferences.settings.collect { settings ->
                        binding.btnOpenBtDevDiag.visibility =
                            if (settings.developerModeEnabled) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    VisteonCommCoordinator.uiState.collect { ui ->
                        renderUi(ui)
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!receiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    bluetoothReceiver,
                    IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED
                )
                receiverRegistered = true
            }
        }
        VisteonCommCoordinator.refreshEnvironmentStatus()
    }

    override fun onResume() {
        super.onResume()
        VisteonSystemBars.apply(this)
        VisteonCommCoordinator.refreshEnvironmentStatus()
    }

    override fun onStop() {
        super.onStop()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(bluetoothReceiver) }
            receiverRegistered = false
        }
    }

    private fun toggleScan() {
        val ui = VisteonCommCoordinator.uiState.value
        if (!ui.hasPermissions) {
            permissionLauncher.launch(BlePermissionHelper.requiredBlePermissions())
            return
        }
        if (!ui.isBluetoothEnabled) {
            try {
                enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: SecurityException) {
                Toast.makeText(this, "Enable Bluetooth in system settings", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
            if (ui.classicState.isDiscovering) VisteonCommCoordinator.stopClassicDiscovery()
            else VisteonCommCoordinator.startClassicDiscovery()
        } else {
            if (ui.bleState.isScanning) VisteonCommCoordinator.stopBleScan()
            else VisteonCommCoordinator.startBleScan()
        }
    }

    private fun connectToDevice(address: String, name: String?) {
        val ui = VisteonCommCoordinator.uiState.value
        if (!ui.hasPermissions) {
            permissionLauncher.launch(BlePermissionHelper.requiredBlePermissions())
            return
        }
        if (ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM) {
            VisteonCommCoordinator.connectClassicDevice(address, name)
        } else {
            VisteonCommCoordinator.connectBleDevice(address, name)
        }
    }

    private fun renderUi(ui: VisteonCommUiState) {
        val isClassic = ui.selectedTransport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM

        binding.tvConnBtStatusSubtitle.text = when {
            !ui.isBluetoothAdapterAvailable -> "Bluetooth hardware unavailable"
            !ui.hasPermissions -> "Permissions required"
            !ui.isBluetoothEnabled -> "Disabled — turn on Bluetooth"
            isClassic -> "Classic Bluetooth • Ready to connect"
            else -> "Bluetooth Low Energy • Ready to connect"
        }

        if (!ui.hasPermissions || (!ui.isBluetoothEnabled && ui.isBluetoothAdapterAvailable)) {
            binding.btnConnEnableOrPerm.visibility = View.VISIBLE
            binding.btnConnEnableOrPerm.text = if (!ui.hasPermissions) "Grant" else "Enable"
        } else {
            binding.btnConnEnableOrPerm.visibility = View.GONE
        }

        val cardState = VisteonCommCoordinator.resolveConnectionCardState(ui)
        binding.tvConnActiveDeviceName.text = cardState.title
        binding.tvConnActiveStateLabel.text = cardState.subtitle

        val dotColor = when (cardState.mode) {
            ConnectionCardMode.CONNECTED -> R.color.visteon_status_green
            ConnectionCardMode.CONNECTING,
            ConnectionCardMode.RECONNECTING -> R.color.visteon_status_amber
            ConnectionCardMode.FAILED -> R.color.visteon_danger_red
            ConnectionCardMode.EMPTY -> R.color.visteon_text_muted
        }
        binding.viewConnActiveDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))

        binding.layoutConnActiveActions.visibility =
            if (cardState.showDisconnectButton || cardState.showSecondaryAction) View.VISIBLE else View.GONE

        binding.btnConnDisconnect.visibility =
            if (cardState.showDisconnectButton) View.VISIBLE else View.GONE
        binding.btnConnDisconnect.isEnabled = cardState.showDisconnectButton
        binding.btnConnDisconnect.text = cardState.disconnectButtonLabel

        binding.btnConnReconnectOrForget.visibility =
            if (cardState.showSecondaryAction) View.VISIBLE else View.GONE
        binding.btnConnReconnectOrForget.isEnabled = cardState.showSecondaryAction
        binding.btnConnReconnectOrForget.text = cardState.secondaryActionLabel

        val isScanning = if (isClassic) ui.classicState.isDiscovering else ui.bleState.isScanning
        binding.btnConnScan.text = if (isScanning) "Stop Scanning" else "Scan for Devices"

        val devices = VisteonCommCoordinator.buildConnectionDeviceList(ui)
        deviceAdapter.submitList(devices) {
            binding.rvConnDevices.requestLayout()
        }
        binding.tvConnEmptyDevices.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
        if (devices.isEmpty()) {
            binding.tvConnEmptyDevices.text = when {
                !ui.hasPermissions -> "Grant Bluetooth permissions to view paired and nearby devices."
                !ui.isBluetoothEnabled -> "Bluetooth is off. Turn on Bluetooth to view devices."
                isScanning -> "Scanning for nearby Bluetooth devices..."
                else -> "No paired or discovered devices yet. Tap Scan for Devices below."
            }
        }
    }

    private class ConnectionDeviceListAdapter(
        private val onConnectClick: (ConnectionDeviceListItem) -> Unit
    ) : ListAdapter<ConnectionDeviceListItem, ConnectionDeviceListAdapter.VH>(DIFF) {

        class VH(val binding: ItemVisteonConnectionDeviceBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemVisteonConnectionDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            holder.binding.tvDeviceItemName.text = item.name
            holder.binding.tvDeviceItemMeta.text = item.subtitle
            holder.binding.btnDeviceItemAction.text = when {
                item.isConnected -> "Connected"
                item.isConnecting -> "Connecting"
                else -> "Connect"
            }
            holder.binding.btnDeviceItemAction.isEnabled = !item.isConnected && !item.isConnecting
            holder.binding.btnDeviceItemAction.setOnClickListener { onConnectClick(item) }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<ConnectionDeviceListItem>() {
                override fun areItemsTheSame(a: ConnectionDeviceListItem, b: ConnectionDeviceListItem) =
                    a.address == b.address

                override fun areContentsTheSame(a: ConnectionDeviceListItem, b: ConnectionDeviceListItem) =
                    a == b
            }
        }
    }
}
