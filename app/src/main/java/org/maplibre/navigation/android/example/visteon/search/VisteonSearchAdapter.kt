package org.maplibre.navigation.android.example.visteon.search

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.maplibre.navigation.android.example.databinding.ItemVisteonSearchResultBinding

class VisteonSearchAdapter(
    private val onResultSelected: (VisteonSearchResult) -> Unit
) : RecyclerView.Adapter<VisteonSearchAdapter.ViewHolder>() {

    private val items = mutableListOf<VisteonSearchResult>()

    fun submitList(newItems: List<VisteonSearchResult>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemVisteonSearchResultBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(private val binding: ItemVisteonSearchResultBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(result: VisteonSearchResult) {
            binding.tvPlaceName.text = result.name
            binding.tvPlaceDescription.text = result.description
            binding.root.setOnClickListener {
                onResultSelected(result)
            }
        }
    }
}
