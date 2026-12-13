/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import android.content.res.ColorStateList
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import org.amnezia.awg.R
import org.amnezia.awg.databinding.MenuRowBinding

/** The icon at the end of a menu row. */
enum class MenuRowEnd {
    /** Opens another screen of the app. */
    CHEVRON,

    /** Opens a web page in another app; screen readers hear "Opens in browser". */
    BROWSER,
}

/**
 * Fills in a row included from `menu_row.xml` (Menu, About and Settings screens): the icon in its
 * tile, the title, an optional [badge] chip after it ("NEW"), an optional [subtitle] (or set it
 * later with [setSubtitle]), the [end] icon (none when null) and the click action. A [danger] row
 * (Delete account, the one irreversible action) has a red title and a red-tinted icon tile.
 */
fun MenuRowBinding.setUp(
    @DrawableRes icon: Int,
    @StringRes title: Int,
    end: MenuRowEnd?,
    @StringRes subtitle: Int = 0,
    danger: Boolean = false,
    @StringRes badge: Int = 0,
    onClick: () -> Unit,
) {
    val context = root.context
    menuRowIcon.setImageResource(icon)
    menuRowTitle.setText(title)
    menuRowBadge.isVisible = badge != 0
    if (badge != 0) menuRowBadge.setText(badge)
    menuRowSubtitle.isVisible = subtitle != 0
    if (subtitle != 0) menuRowSubtitle.setText(subtitle)
    menuRowEnd.isVisible = end != null
    when (end) {
        MenuRowEnd.CHEVRON -> {
            menuRowEnd.setImageResource(R.drawable.account_ic_chevron)
            menuRowEnd.contentDescription = null
        }
        MenuRowEnd.BROWSER -> {
            menuRowEnd.setImageResource(R.drawable.account_ic_external)
            menuRowEnd.contentDescription = context.getString(R.string.account_opens_in_browser)
        }
        null -> Unit
    }
    if (danger) {
        val red = ContextCompat.getColor(context, R.color.routevpn_danger_text)
        menuRowTile.setBackgroundResource(R.drawable.account_bg_icon_tile_danger)
        ImageViewCompat.setImageTintList(menuRowIcon, ColorStateList.valueOf(red))
        menuRowTitle.setTextColor(red)
    }
    root.setOnClickListener { onClick() }
}

/** Shows [text] as the row's subtitle (a value that changes, e.g. the split-tunnelling summary). */
fun MenuRowBinding.setSubtitle(text: CharSequence) {
    menuRowSubtitle.text = text
    menuRowSubtitle.isVisible = text.isNotEmpty()
}
