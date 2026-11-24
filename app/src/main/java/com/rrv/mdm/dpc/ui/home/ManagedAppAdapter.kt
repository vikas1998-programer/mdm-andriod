package com.rrv.mdm.dpc.ui.home

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.rrv.mdm.dpc.R
import com.rrv.mdm.dpc.databinding.ItemManagedAppBinding
import com.rrv.mdm.dpc.domain.model.ApplicationInfo
import com.rrv.mdm.dpc.domain.model.InstallStatus
import com.rrv.mdm.dpc.util.AppTileHint
import com.rrv.mdm.dpc.util.IconLoader

class ManagedAppAdapter(
    private val onAppClick: (ApplicationInfo) -> Unit,
    private val onAppLongClick: (ApplicationInfo) -> Unit
) : ListAdapter<ApplicationInfo, ManagedAppAdapter.AppViewHolder>(AppDiffCallback()) {

    /** Packages the active policy gives a download source for; set by the activity before the list is shown. */
    var installablePackages: Set<String> = emptySet()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemManagedAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AppViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class AppViewHolder(private val binding: ItemManagedAppBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(app: ApplicationInfo) {
            binding.tvAppName.text = app.appName

            if (app.icon != null) {
                binding.ivAppIcon.tag = null
                binding.ivAppIcon.setImageDrawable(app.icon)
            } else {
                // Not installed locally: use the catalog icon, falling back to the DPC mark only if it cannot load
                IconLoader.load(app.iconUrl, binding.ivAppIcon, R.drawable.ic_mdm_launcher)
            }

            val hint = AppTileHint.forApp(app.installStatus, app.packageName in installablePackages)
            binding.tvAppHint.visibility = if (hint == AppTileHint.NONE) View.GONE else View.VISIBLE
            binding.tvAppHint.text = when (hint) {
                AppTileHint.TAP_TO_INSTALL -> "Tap to install"
                AppTileHint.TAP_TO_RETRY -> "Install failed - tap to retry"
                AppTileHint.NOT_AVAILABLE -> "Not available yet"
                AppTileHint.NONE -> ""
            }
            binding.layoutAppIconCard.alpha =
                if (hint == AppTileHint.NOT_AVAILABLE) 0.55f else binding.layoutAppIconCard.alpha

            if (app.installStatus == InstallStatus.DOWNLOADING || app.installStatus == InstallStatus.INSTALLING) {
                binding.pbAppInstall.visibility = View.VISIBLE
                binding.layoutAppIconCard.alpha = 0.6f
            } else {
                binding.pbAppInstall.visibility = View.GONE
                binding.layoutAppIconCard.alpha = 1.0f
            }

            binding.root.setOnClickListener { onAppClick(app) }
            binding.root.setOnLongClickListener {
                onAppLongClick(app)
                true
            }
        }
    }

    class AppDiffCallback : DiffUtil.ItemCallback<ApplicationInfo>() {
        override fun areItemsTheSame(oldItem: ApplicationInfo, newItem: ApplicationInfo): Boolean {
            return oldItem.packageName == newItem.packageName
        }

        override fun areContentsTheSame(oldItem: ApplicationInfo, newItem: ApplicationInfo): Boolean {
            return oldItem == newItem
        }
    }
}
