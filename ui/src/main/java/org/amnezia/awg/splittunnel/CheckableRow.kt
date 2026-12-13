/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.splittunnel

import android.view.View
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/**
 * Rows that act as one switch or radio button (the split-tunnelling screen): the row is the touch
 * target, the switch inside it is decoration (not focusable, hidden from screen readers), and
 * screen readers hear the row's texts as one item with the state, e.g. "Chrome, switch, on".
 */
internal object CheckableRow {
    const val SWITCH = "android.widget.Switch"
    const val RADIO = "android.widget.RadioButton"

    /** Makes [row] read as a [className] ([SWITCH] or [RADIO]) whose state is [isChecked]. */
    fun install(row: View, className: String, isChecked: () -> Boolean) {
        ViewCompat.setAccessibilityDelegate(
            row,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = className
                    info.isCheckable = true
                    // The int (tri-state) setter is new in Android 16; the compat class maps it to
                    // this one on older versions anyway.
                    @Suppress("DEPRECATION")
                    info.isChecked = isChecked()
                }
            },
        )
    }
}
