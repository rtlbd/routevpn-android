/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import org.amnezia.awg.R
import org.amnezia.awg.databinding.MainTabBinding
import org.amnezia.awg.databinding.MainTabsBinding

/** The entries of the floating bar at the bottom of the VPN screen and the menu. */
enum class MainTab { HOME, LOCATIONS, MENU }

/**
 * Fills in the bar included from `main_tabs.xml`. [selected] is the screen it is on; tapping that
 * one does nothing. LOCATIONS is never selected: it opens the location sheet over the VPN screen.
 */
fun MainTabsBinding.setUp(selected: MainTab, onTab: (MainTab) -> Unit) {
    fun MainTabBinding.bind(tab: MainTab, icon: Int, label: Int) {
        mainTabIcon.setImageResource(icon)
        mainTabLabel.setText(label)
        root.isSelected = tab == selected
        root.setOnClickListener { if (tab != selected) onTab(tab) }
    }
    mainTabHome.bind(MainTab.HOME, R.drawable.main_ic_home, R.string.main_tab_home)
    mainTabLocations.bind(MainTab.LOCATIONS, R.drawable.main_ic_locations, R.string.main_tab_locations)
    mainTabMenu.bind(MainTab.MENU, R.drawable.vpn_ic_menu, R.string.account_menu_title)
}
