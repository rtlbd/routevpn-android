/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.amnezia.awg.R
import org.amnezia.awg.databinding.SplitTunnelAppItemBinding
import org.amnezia.awg.databinding.SplitTunnelHeaderItemBinding
import org.amnezia.awg.databinding.SplitTunnelMessageItemBinding

/**
 * The split-tunnelling app list: group labels, app rows (icon, label, "System app" tag, switch;
 * the rows of a group drawn as one card) and the loading / no-results lines. Icons load through
 * [icons] in [scope] (the screen's lifecycle scope), off the main thread.
 *
 * Each app row is one switch for screen readers ("Chrome, switch, on"). A tap flips the row at
 * once (so TalkBack reads the new state) and calls [onToggle]; the list then follows the stored
 * setting.
 */
class SplitTunnelAdapter(
    private val icons: AppIconLoader,
    private val scope: CoroutineScope,
    private val onToggle: (packageName: String) -> Unit,
) : ListAdapter<SplitTunnelRow, RecyclerView.ViewHolder>(Diff) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is SplitTunnelRow.Header -> TYPE_HEADER
        is SplitTunnelRow.App -> TYPE_APP
        SplitTunnelRow.Loading, SplitTunnelRow.NoResults, SplitTunnelRow.NoApps -> TYPE_MESSAGE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(SplitTunnelHeaderItemBinding.inflate(inflater, parent, false))
            TYPE_APP -> AppHolder(SplitTunnelAppItemBinding.inflate(inflater, parent, false))
            else -> MessageHolder(SplitTunnelMessageItemBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is SplitTunnelRow.Header -> (holder as HeaderHolder).bind(row)
            is SplitTunnelRow.App -> (holder as AppHolder).bind(row)
            SplitTunnelRow.Loading, SplitTunnelRow.NoResults, SplitTunnelRow.NoApps -> (holder as MessageHolder).bind(row)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        (holder as? AppHolder)?.unbind()
    }

    private class HeaderHolder(private val binding: SplitTunnelHeaderItemBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: SplitTunnelRow.Header) {
            val context = binding.root.context
            binding.splitHeader.text = when (row.group) {
                AppGroup.SELECTED -> context.getString(R.string.split_tunnel_group_selected, row.count)
                AppGroup.ALL -> context.getString(R.string.split_tunnel_group_all)
                AppGroup.RESULTS -> context.getString(R.string.split_tunnel_group_results, row.count)
            }
        }
    }

    private class MessageHolder(private val binding: SplitTunnelMessageItemBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: SplitTunnelRow) {
            binding.splitProgress.isVisible = row == SplitTunnelRow.Loading
            binding.splitMessage.isVisible = row != SplitTunnelRow.Loading
            when (row) {
                SplitTunnelRow.NoResults -> binding.splitMessage.setText(R.string.split_tunnel_no_results)
                SplitTunnelRow.NoApps -> binding.splitMessage.setText(R.string.split_tunnel_no_apps)
                else -> binding.splitMessage.text = null
            }
        }
    }

    private inner class AppHolder(private val binding: SplitTunnelAppItemBinding) : RecyclerView.ViewHolder(binding.root) {
        private var packageName: String? = null
        private var checked = false
        private var iconJob: Job? = null

        init {
            binding.root.setOnClickListener {
                val name = packageName ?: return@setOnClickListener
                setChecked(!checked)
                onToggle(name)
            }
            CheckableRow.install(binding.root, CheckableRow.SWITCH) { checked }
        }

        fun bind(row: SplitTunnelRow.App) {
            val app = row.app
            binding.root.setBackgroundResource(background(row.position))
            binding.splitAppDivider.isVisible = row.position.dividerAbove
            binding.splitAppLabel.text = app.label
            binding.splitAppSystem.isVisible = app.system
            setChecked(row.selected)
            if (packageName != app.packageName) {
                // Another app in a recycled row: no switch animation from the previous app's state.
                binding.splitAppSwitch.jumpDrawablesToCurrentState()
                packageName = app.packageName
                loadIcon(app.packageName)
            }
        }

        fun unbind() {
            iconJob?.cancel()
            iconJob = null
            packageName = null
        }

        private fun setChecked(value: Boolean) {
            checked = value
            binding.splitAppSwitch.isChecked = value
        }

        private fun loadIcon(name: String) {
            iconJob?.cancel()
            val cached = icons.cached(name)
            if (cached != null) {
                binding.splitAppIcon.setImageBitmap(cached)
                return
            }
            binding.splitAppIcon.setImageResource(R.drawable.split_tunnel_bg_icon_placeholder)
            iconJob = scope.launch {
                val bitmap = icons.load(name) ?: return@launch
                if (packageName == name) binding.splitAppIcon.setImageBitmap(bitmap)
            }
        }
    }

    private object Diff : DiffUtil.ItemCallback<SplitTunnelRow>() {
        override fun areItemsTheSame(oldItem: SplitTunnelRow, newItem: SplitTunnelRow) = oldItem.key == newItem.key
        override fun areContentsTheSame(oldItem: SplitTunnelRow, newItem: SplitTunnelRow) = oldItem == newItem
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_APP = 1
        private const val TYPE_MESSAGE = 2

        fun background(position: RowPosition): Int = when (position) {
            RowPosition.SINGLE -> R.drawable.split_tunnel_bg_row_single
            RowPosition.FIRST -> R.drawable.split_tunnel_bg_row_first
            RowPosition.MIDDLE -> R.drawable.split_tunnel_bg_row_middle
            RowPosition.LAST -> R.drawable.split_tunnel_bg_row_last
        }
    }
}
