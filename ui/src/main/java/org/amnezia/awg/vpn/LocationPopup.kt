/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.appcompat.widget.ListPopupWindow
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import org.amnezia.awg.R
import org.amnezia.awg.databinding.VpnLocationItemBinding

/**
 * The server location dropdown (Countries design): "CHOOSE A LOCATION", AUTO first, then the
 * countries, the selected one highlighted and checked. Opens above [anchor] when there is no room
 * below it (the field sits at the bottom of the screen).
 */
class LocationPopup(
    private val context: Context,
    private val anchor: View,
    private val onPick: (LocationOption) -> Unit,
    private val onShownChanged: (Boolean) -> Unit,
) {
    private val adapter = Adapter()
    private val popup = ListPopupWindow(context).apply {
        anchorView = anchor
        isModal = true
        setBackgroundDrawable(ContextCompat.getDrawable(context, R.drawable.vpn_bg_popup))
        setAdapter(adapter)
        promptPosition = ListPopupWindow.POSITION_PROMPT_ABOVE
        setPromptView(LayoutInflater.from(context).inflate(R.layout.vpn_location_header, null, false))
        setOnItemClickListener { _, _, position, _ ->
            val option = adapter.getItem(position)
            dismiss()
            onPick(option)
        }
        setOnDismissListener { onShownChanged(false) }
    }

    val isShowing: Boolean
        get() = popup.isShowing

    fun show(options: List<LocationOption>, selected: String) {
        adapter.update(options, selected)
        popup.width = anchor.width
        popup.show()
        popup.listView?.apply {
            divider = null
            dividerHeight = 0
            selector = ContextCompat.getDrawable(context, android.R.color.transparent)
        }
        onShownChanged(true)
    }

    /** Refreshes the rows while open (locations arrived, selection changed). */
    fun update(options: List<LocationOption>, selected: String) {
        if (popup.isShowing) adapter.update(options, selected)
    }

    fun dismiss() {
        if (popup.isShowing) popup.dismiss()
    }

    private inner class Adapter : BaseAdapter() {
        private var options: List<LocationOption> = emptyList()
        private var selected: String = LocationOption.AUTO_CODE

        fun update(options: List<LocationOption>, selected: String) {
            this.options = options
            this.selected = selected
            notifyDataSetChanged()
        }

        override fun getCount() = options.size

        override fun getItem(position: Int): LocationOption = options[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val binding = convertView?.let { VpnLocationItemBinding.bind(it) }
                ?: VpnLocationItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val option = options[position]
            val isSelected = option.code == selected
            binding.vpnItemAutoIcon.isVisible = option.isAuto
            binding.vpnItemCode.isVisible = !option.isAuto
            binding.vpnItemCode.text = option.badge
            binding.vpnItemName.text = VpnTexts.locationName(context, option)
            binding.vpnItemDetail.text = VpnTexts.locationDetail(context, option)
            binding.vpnItemCheck.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
            binding.root.isActivated = isSelected
            return binding.root
        }
    }
}
