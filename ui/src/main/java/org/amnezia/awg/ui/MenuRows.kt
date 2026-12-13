/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

/** Rules for rows that share a card (Menu and About screens). Plain Kotlin, JVM-tested. */
object MenuRows {
    /**
     * For the rows of one card, top to bottom, which are [visible]: whether the divider above each
     * row shows. A divider only ever separates two visible rows, so hidden rows leave no double or
     * dangling line. The first entry is always false.
     */
    fun dividersAbove(visible: List<Boolean>): List<Boolean> {
        var anyAbove = false
        return visible.map { shown ->
            val divider = shown && anyAbove
            anyAbove = anyAbove || shown
            divider
        }
    }
}
