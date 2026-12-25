/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import android.content.Context
import kotlin.math.roundToInt

/** Text screens stay readable on a tablet or a sideways phone: one centred column, not lines across the whole window. */
object ContentColumn {
    private const val MAX_WIDTH_DP = 600
    private const val MIN_PADDING_DP = 20

    /** Padding in pixels for each side, so that the content in between is at most [MAX_WIDTH_DP] wide. */
    fun sidePadding(context: Context): Int =
        (sidePaddingDp(context.resources.configuration.screenWidthDp) * context.resources.displayMetrics.density).roundToInt()

    /** The same in dp for a window [windowWidthDp] wide. */
    fun sidePaddingDp(windowWidthDp: Int): Int = maxOf(MIN_PADDING_DP, (windowWidthDp - MAX_WIDTH_DP) / 2)
}
