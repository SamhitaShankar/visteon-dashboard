package org.maplibre.navigation.android.example.visteon.ble

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import org.maplibre.navigation.android.example.databinding.ItemBleScanDeviceBinding

class BleScanDeviceAdapter(
    private val onConnectClicked: (BleScanDevice) -> Unit,
    private val onRevokeClicked: (BleScanDevice) -> Unit
) : ListAdapter<BleScanDevice, BleScanDeviceAdapter.DeviceViewHolder>(DiffCallback) {

    class DeviceViewHolder(
        private val binding: ItemBleScanDeviceBinding,
        private val onConnectClicked: (BleScanDevice) -> Unit,
        private val onRevokeClicked: (BleScanDevice) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(device: BleScanDevice) {
            val badges = buildList {
                if (device.hasVisteonService) add("VISTEON-SVC")
                if (device.isAuthorized) add("AUTHORIZED")
            }.joinToString(" | ")

            binding.tvDeviceName.text = device.name
            binding.tvDeviceMeta.text = buildString {
                append("${device.address}  RSSI:${device.rssi} dBm")
                if (badges.isNotEmpty()) {
                    append("\n$badges")
                }
            }
            binding.btnRevokeDevice.visibility = if (device.isAuthorized) View.VISIBLE else View.GONE
            binding.btnConnectDevice.text = if (device.isAuthorized) "Connect" else "Authorize & Connect"
            binding.btnConnectDevice.setOnClickListener { onConnectClicked(device) }
            binding.btnRevokeDevice.setOnClickListener { onRevokeClicked(device) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceViewHolder {
        val binding = ItemBleScanDeviceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return DeviceViewHolder(binding, onConnectClicked, onRevokeClicked)
    }

    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private object DiffCallback : DiffUtil.ItemCallback<BleScanDevice>() {
        override fun areItemsTheSame(oldItem: BleScanDevice, newItem: BleScanDevice): Boolean {
            return oldItem.address == newItem.address
        }

        override fun areContentsTheSame(oldItem: BleScanDevice, newItem: BleScanDevice): Boolean {
            return oldItem == newItem
        }
    }
}
