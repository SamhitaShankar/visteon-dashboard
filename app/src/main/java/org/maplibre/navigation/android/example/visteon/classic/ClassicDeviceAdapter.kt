package org.maplibre.navigation.android.example.visteon.classic

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.maplibre.navigation.android.example.databinding.ItemBleScanDeviceBinding

class ClassicDeviceAdapter(
    private val onConnectClicked: (ClassicBluetoothDevice) -> Unit,
    private val onRevokeClicked: (ClassicBluetoothDevice) -> Unit
) : ListAdapter<ClassicBluetoothDevice, ClassicDeviceAdapter.ViewHolder>(DiffCallback) {

    class ViewHolder(
        private val binding: ItemBleScanDeviceBinding,
        private val onConnectClicked: (ClassicBluetoothDevice) -> Unit,
        private val onRevokeClicked: (ClassicBluetoothDevice) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(device: ClassicBluetoothDevice) {
            val statusBadges = buildList {
                if (device.isBonded) add("BONDED") else if (device.isBonding) add("PAIRING") else add("UNPAIRED")
                if (device.isAuthorized) add("AUTHORIZED")
            }.joinToString(" | ")

            binding.tvDeviceName.text = device.name
            binding.tvDeviceMeta.text = buildString {
                append(device.address)
                if (device.rssi != null) append("  RSSI:${device.rssi} dBm")
                append("\n$statusBadges")
            }

            binding.btnRevokeDevice.visibility = if (device.isAuthorized) View.VISIBLE else View.GONE
            binding.btnConnectDevice.text = when {
                !device.isBonded -> "Pair & Connect"
                device.isAuthorized -> "Connect"
                else -> "Auth & Connect"
            }
            binding.btnConnectDevice.setOnClickListener { onConnectClicked(device) }
            binding.btnRevokeDevice.setOnClickListener { onRevokeClicked(device) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBleScanDeviceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding, onConnectClicked, onRevokeClicked)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private object DiffCallback : DiffUtil.ItemCallback<ClassicBluetoothDevice>() {
        override fun areItemsTheSame(oldItem: ClassicBluetoothDevice, newItem: ClassicBluetoothDevice): Boolean {
            return oldItem.address == newItem.address
        }

        override fun areContentsTheSame(oldItem: ClassicBluetoothDevice, newItem: ClassicBluetoothDevice): Boolean {
            return oldItem == newItem
        }
    }
}
