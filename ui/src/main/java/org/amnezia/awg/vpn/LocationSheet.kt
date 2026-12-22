/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.amnezia.awg.R
import org.amnezia.awg.databinding.VpnLocationCityBinding
import org.amnezia.awg.databinding.VpnLocationRowBinding
import org.amnezia.awg.databinding.VpnLocationSheetBinding
import org.amnezia.awg.ui.CountryFlags

/**
 * The location sheet: search, AUTO, recent regions, then the countries with round flags; a country
 * with several regions opens to list them (cities). The rows come from [LocationList]; picking a
 * region or AUTO closes the sheet and calls [onPick].
 */
class LocationSheet(
    private val context: Context,
    private val onPick: (LocationOption) -> Unit,
    private val onShownChanged: (Boolean) -> Unit,
) {
    private var dialog: BottomSheetDialog? = null
    private var binding: VpnLocationSheetBinding? = null
    private val adapter = Adapter()
    private var options: List<LocationOption> = emptyList()
    private var selected: String = LocationOption.AUTO_CODE
    private var recent: List<String> = emptyList()
    private var query: String = ""
    private var expanded: Set<String> = emptySet()
    private val gapAfterCities = (8 * context.resources.displayMetrics.density).toInt()

    val isShowing: Boolean
        get() = dialog?.isShowing == true

    fun show(options: List<LocationOption>, selected: String, recent: List<String>) {
        if (isShowing) return
        this.options = options
        this.selected = selected
        this.recent = recent
        query = ""
        expanded = LocationList.initiallyExpanded(options, selected)

        val b = VpnLocationSheetBinding.inflate(LayoutInflater.from(context))
        val d = BottomSheetDialog(context, R.style.ThemeOverlay_RouteVPN_BottomSheet)
        val height = (context.resources.displayMetrics.heightPixels * SHEET_HEIGHT).toInt()
        d.setContentView(b.root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        d.behavior.skipCollapsed = true
        d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        b.locationList.layoutManager = LinearLayoutManager(context)
        b.locationList.adapter = adapter
        b.locationSheetClose.setOnClickListener { d.dismiss() }
        b.locationSearch.doAfterTextChanged { setQuery(it?.toString().orEmpty()) }
        d.setOnDismissListener {
            if (dialog === d) {
                dialog = null
                binding = null
                onShownChanged(false)
            }
        }
        dialog = d
        binding = b
        render(scrollToSelected = true)
        d.show()
        onShownChanged(true)
    }

    /** Refreshes the rows while open (locations arrived, selection changed). */
    fun update(options: List<LocationOption>, selected: String, recent: List<String>) {
        if (!isShowing) return
        if (options == this.options && selected == this.selected && recent == this.recent) return
        this.options = options
        this.selected = selected
        this.recent = recent
        render()
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    private fun setQuery(value: String) {
        val wasSearching = query.isNotBlank()
        query = value
        val searching = value.isNotBlank()
        if (searching && !wasSearching) expanded = LocationList.allExpandable(options)
        if (!searching && wasSearching) expanded = LocationList.initiallyExpanded(options, selected)
        render()
    }

    private fun toggle(countryCode: String) {
        expanded = if (countryCode in expanded) expanded - countryCode else expanded + countryCode
        render()
    }

    private fun pick(option: LocationOption) {
        dismiss()
        onPick(option)
    }

    private fun render(scrollToSelected: Boolean = false) {
        val rows = LocationList.rows(options, selected, recent, query, expanded, VpnTexts.locale(context))
        adapter.submitList(rows) {
            if (!scrollToSelected) return@submitList
            val at = rows.indexOfFirst { (it is LocationRow.City && it.selected) || (it is LocationRow.Country && it.single != null && it.selected) }
            if (at > 0) binding?.locationList?.scrollToPosition(at)
        }
    }

    private inner class Adapter : ListAdapter<LocationRow, RecyclerView.ViewHolder>(Diff) {
        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is LocationRow.Header -> TYPE_HEADER
            is LocationRow.City -> TYPE_CITY
            is LocationRow.NoMatch -> TYPE_EMPTY
            else -> TYPE_ROW
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_HEADER -> TextHolder(inflater.inflate(R.layout.vpn_location_section, parent, false) as TextView)
                TYPE_EMPTY -> TextHolder(inflater.inflate(R.layout.vpn_location_empty, parent, false) as TextView)
                TYPE_CITY -> CityHolder(VpnLocationCityBinding.inflate(inflater, parent, false))
                else -> RowHolder(VpnLocationRowBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = getItem(position)) {
                is LocationRow.Header -> (holder as TextHolder).view.setText(
                    if (row.section == LocationRow.Section.RECENT) R.string.vpn_location_recent else R.string.vpn_location_all,
                )
                is LocationRow.NoMatch -> (holder as TextHolder).view.text =
                    context.getString(R.string.vpn_location_no_match, row.query)
                is LocationRow.City -> (holder as CityHolder).bind(row)
                is LocationRow.Auto -> (holder as RowHolder).bindAuto(row)
                is LocationRow.Recent -> (holder as RowHolder).bindRecent(row)
                is LocationRow.Country -> (holder as RowHolder).bindCountry(row)
            }
        }
    }

    private class TextHolder(val view: TextView) : RecyclerView.ViewHolder(view)

    private inner class RowHolder(private val b: VpnLocationRowBinding) : RecyclerView.ViewHolder(b.root) {
        fun bindAuto(row: LocationRow.Auto) {
            LocationBadge.bind(b.locationRowBadge, b.locationRowAuto, b.locationRowCode, b.locationRowFlag, LocationOption.AUTO)
            b.locationRowName.text = context.getString(R.string.routevpn_auto)
            b.locationRowName.setTextColor(color(R.color.routevpn_text_primary))
            setDetail(context.getString(R.string.routevpn_auto_subtitle))
            bindLoad(b.locationRowLoad, null)
            b.locationRowCheck.isVisible = row.selected
            b.locationRowChevron.isVisible = false
            finish(row.selected, null) { pick(LocationOption.AUTO) }
        }

        fun bindRecent(row: LocationRow.Recent) {
            val option = row.option
            LocationBadge.bind(b.locationRowBadge, b.locationRowAuto, b.locationRowCode, b.locationRowFlag, option)
            b.locationRowName.text = VpnTexts.locationName(context, option)
            b.locationRowName.setTextColor(color(R.color.routevpn_text_primary))
            setDetail(VpnTexts.locationDetail(context, option))
            bindLoad(b.locationRowLoad, option.load)
            b.locationRowCheck.isVisible = false
            b.locationRowChevron.isVisible = false
            finish(false, null) { pick(option) }
        }

        fun bindCountry(row: LocationRow.Country) {
            val single = row.single
            LocationBadge.bind(b.locationRowBadge, b.locationRowAuto, b.locationRowCode, b.locationRowFlag, row.regions.first())
            b.locationRowName.text = row.name
            b.locationRowName.setTextColor(color(if (single == null && row.selected) R.color.routevpn_link else R.color.routevpn_text_primary))
            if (single != null) {
                setDetail(single.cityLabel)
                bindLoad(b.locationRowLoad, single.load)
                b.locationRowCheck.isVisible = row.selected
                b.locationRowChevron.isVisible = false
                finish(row.selected, null) { pick(single) }
            } else {
                setDetail(context.resources.getQuantityString(R.plurals.vpn_location_cities, row.regions.size, row.regions.size))
                bindLoad(b.locationRowLoad, null)
                b.locationRowCheck.isVisible = false
                b.locationRowChevron.isVisible = true
                b.locationRowChevron.rotation = if (row.expanded) 180f else 0f
                finish(false, row.expanded) { toggle(row.countryCode) }
            }
        }

        private fun setDetail(text: String) {
            b.locationRowDetail.text = text
            b.locationRowDetail.isVisible = text.isNotEmpty()
        }

        /** [expanded] is null for a row that picks, true/false for a country that opens. */
        private fun finish(selected: Boolean, expanded: Boolean?, onClick: () -> Unit) {
            b.root.isActivated = selected
            b.root.isSelected = selected
            ViewCompat.setStateDescription(
                b.root,
                expanded?.let { context.getString(if (it) R.string.vpn_location_expanded else R.string.vpn_location_collapsed) },
            )
            b.root.setOnClickListener { onClick() }
        }
    }

    private inner class CityHolder(private val b: VpnLocationCityBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: LocationRow.City) {
            b.locationCityName.text = row.option.cityLabel
            bindLoad(b.locationCityLoad, row.option.load)
            b.locationCityCheck.visibility = if (row.selected) View.VISIBLE else View.INVISIBLE
            b.root.isActivated = row.selected
            b.root.isSelected = row.selected
            (b.root.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = if (row.last) gapAfterCities else 0
            b.root.setOnClickListener { pick(row.option) }
        }
    }

    private fun bindLoad(view: TextView, load: ServerLoad?) {
        view.isVisible = load != null
        when (load) {
            ServerLoad.LOW -> setLoad(view, R.string.vpn_load_low, R.color.routevpn_success_text)
            ServerLoad.MEDIUM -> setLoad(view, R.string.vpn_load_medium, R.color.routevpn_connecting)
            ServerLoad.HIGH -> setLoad(view, R.string.vpn_load_high, R.color.routevpn_danger_text)
            null -> view.text = null
        }
    }

    private fun setLoad(view: TextView, text: Int, @ColorRes colour: Int) {
        view.setText(text)
        view.setTextColor(color(colour))
    }

    private fun color(@ColorRes id: Int) = ContextCompat.getColor(context, id)

    private object Diff : DiffUtil.ItemCallback<LocationRow>() {
        override fun areItemsTheSame(oldItem: LocationRow, newItem: LocationRow): Boolean = key(oldItem) == key(newItem)

        override fun areContentsTheSame(oldItem: LocationRow, newItem: LocationRow): Boolean = oldItem == newItem

        private fun key(row: LocationRow): String = when (row) {
            is LocationRow.Auto -> "auto"
            is LocationRow.Header -> "header:${row.section}"
            is LocationRow.Recent -> "recent:${row.option.code}"
            is LocationRow.Country -> "country:${row.countryCode}"
            is LocationRow.City -> "city:${row.option.code}"
            is LocationRow.NoMatch -> "none"
        }
    }

    private companion object {
        const val TYPE_ROW = 0
        const val TYPE_CITY = 1
        const val TYPE_HEADER = 2
        const val TYPE_EMPTY = 3

        /** Share of the screen height the sheet takes. */
        const val SHEET_HEIGHT = 0.85f
    }
}

/** The round badge of a location: AUTO bolt, the country's flag, or its code when there is no flag. */
internal object LocationBadge {
    fun bind(frame: View, auto: ImageView, code: TextView, flag: ImageView, option: LocationOption) {
        val flagRes = if (option.isAuto) null else CountryFlags.of(option.badge.take(2))
        auto.isVisible = option.isAuto
        flag.isVisible = flagRes != null
        code.isVisible = !option.isAuto && flagRes == null
        if (flagRes != null) flag.setImageResource(flagRes) else flag.setImageDrawable(null)
        code.text = option.badge
        frame.background = if (flagRes != null) null else ContextCompat.getDrawable(frame.context, R.drawable.vpn_bg_badge_round)
    }
}
