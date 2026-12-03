package org.maplibre.navigation.android.example.visteon.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.visteon.calls.PhoneCallRecord
import org.maplibre.navigation.android.example.visteon.calls.PhoneCallStatus
import org.maplibre.navigation.android.example.visteon.fuel.PetrolPumpStation
import org.maplibre.navigation.android.example.visteon.phone.PhoneNotificationItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PhoneNotificationsAdapter : RecyclerView.Adapter<PhoneNotificationsAdapter.VH>() {

    private var items: List<PhoneNotificationItem> = emptyList()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun submitList(newItems: List<PhoneNotificationItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val appName: TextView = view.findViewById(R.id.tvNotifAppName)
        val timestamp: TextView = view.findViewById(R.id.tvNotifTimestamp)
        val title: TextView = view.findViewById(R.id.tvNotifTitle)
        val message: TextView = view.findViewById(R.id.tvNotifMessage)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_phone_notification, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.appName.text = item.appName
        holder.timestamp.text = timeFormat.format(Date(item.timestampMs))
        holder.title.text = item.title
        holder.message.text = item.message
    }

    override fun getItemCount(): Int = items.size
}

class PhoneCallsAdapter : RecyclerView.Adapter<PhoneCallsAdapter.VH>() {

    private var items: List<PhoneCallRecord> = emptyList()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun submitList(newItems: List<PhoneCallRecord>) {
        items = newItems
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val primary: TextView = view.findViewById(R.id.tvCallCallerPrimary)
        val secondary: TextView = view.findViewById(R.id.tvCallCallerSecondary)
        val badge: TextView = view.findViewById(R.id.tvCallStatusBadge)
        val time: TextView = view.findViewById(R.id.tvCallTime)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_phone_call, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val displayPrimary = item.callerName ?: item.phoneNumber ?: "Unknown Caller"
        val displaySecondary = buildString {
            if (!item.callerName.isNullOrBlank() && !item.phoneNumber.isNullOrBlank()) {
                append(item.phoneNumber)
            } else if (item.phoneNumber == null) {
                append("Number hidden or permission not granted")
            }
            if (item.durationSeconds != null && item.durationSeconds > 0L) {
                if (isNotEmpty()) append(" • ")
                append("${item.durationSeconds}s")
            }
        }
        holder.primary.text = displayPrimary
        holder.secondary.text = displaySecondary.ifBlank { item.status.label }
        holder.badge.text = item.status.label
        holder.badge.setTextColor(
            Color.parseColor(
                when (item.status) {
                    PhoneCallStatus.MISSED -> "#DC2626"
                    PhoneCallStatus.INCOMING -> "#1565C0"
                    PhoneCallStatus.ONGOING -> "#15803D"
                    else -> "#475569"
                }
            )
        )
        holder.time.text = timeFormat.format(Date(item.timestampMs))
    }

    override fun getItemCount(): Int = items.size
}

class NearbyPetrolPumpsAdapter(
    private val onNavigateClicked: (PetrolPumpStation) -> Unit
) : RecyclerView.Adapter<NearbyPetrolPumpsAdapter.VH>() {

    private var items: List<PetrolPumpStation> = emptyList()

    fun submitList(newItems: List<PetrolPumpStation>) {
        items = newItems
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tvPumpName)
        val address: TextView = view.findViewById(R.id.tvPumpAddress)
        val distance: TextView = view.findViewById(R.id.tvPumpDistance)
        val btnNav: Button = view.findViewById(R.id.btnPumpNavigateMaps)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_petrol_pump, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val station = items[position]
        holder.name.text = station.name
        holder.address.text = station.address?.takeIf { it.isNotBlank() }
            ?: String.format(Locale.US, "%.5f, %.5f", station.latitude, station.longitude)
        holder.distance.text = "${station.formattedDistance} away"
        holder.btnNav.setOnClickListener { onNavigateClicked(station) }
    }

    override fun getItemCount(): Int = items.size
}
