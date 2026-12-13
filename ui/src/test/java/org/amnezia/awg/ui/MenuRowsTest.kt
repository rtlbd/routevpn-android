/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MenuRowsTest {
    @Test
    fun dividerOnlyBetweenTwoVisibleRows() {
        assertEquals(listOf(false, true, true), MenuRows.dividersAbove(listOf(true, true, true)))
        assertEquals(listOf(false, false), MenuRows.dividersAbove(listOf(true, false)))
        assertEquals(listOf(false, false), MenuRows.dividersAbove(listOf(false, true)))
        assertEquals(listOf(false, false), MenuRows.dividersAbove(listOf(false, false)))
    }

    @Test
    fun hiddenRowsInTheMiddleLeaveOneDivider() {
        // Privacy shown, Terms hidden, About shown: one line between Privacy and About.
        assertEquals(listOf(false, false, true), MenuRows.dividersAbove(listOf(true, false, true)))
        // Only About shown: no line at all.
        assertEquals(listOf(false, false, false), MenuRows.dividersAbove(listOf(false, false, true)))
        // Terms and About shown.
        assertEquals(listOf(false, false, true), MenuRows.dividersAbove(listOf(false, true, true)))
    }

    @Test
    fun emptyCard() {
        assertEquals(emptyList<Boolean>(), MenuRows.dividersAbove(emptyList()))
    }
}
