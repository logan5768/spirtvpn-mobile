package com.vpn.client.ui.settings

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.vpn.client.databinding.ItemAppBinding

data class AppItem(
    val packageName: String,
    val appName: String,
    val icon: Drawable?,
    var isExcluded: Boolean
)

/**
 * RecyclerView adapter for the app exclusion list.
 * Shows app icon + name + checkbox.
 */
class AppListAdapter(
    private val items: List<AppItem>,
    private val onToggle: (AppItem, Boolean) -> Unit
) : RecyclerView.Adapter<AppListAdapter.ViewHolder>() {

    inner class ViewHolder(val binding: ItemAppBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.binding.ivAppIcon.setImageDrawable(item.icon)
        holder.binding.tvAppName.text = item.appName
        holder.binding.cbExclude.setOnCheckedChangeListener(null) // prevent recycling triggers
        holder.binding.cbExclude.isChecked = item.isExcluded
        holder.binding.cbExclude.setOnCheckedChangeListener { _, isChecked ->
            item.isExcluded = isChecked
            onToggle(item, isChecked)
        }
    }

    override fun getItemCount() = items.size
}
