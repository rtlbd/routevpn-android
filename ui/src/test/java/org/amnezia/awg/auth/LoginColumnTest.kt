/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import org.junit.Assert.assertEquals
import org.junit.Test

class LoginColumnTest {
    @Test
    fun theFormStaysWhenANoticeAndABannerAppear() {
        val alone = LoginColumn.formTop(room = 800, header = 0, form = 400, footer = 30)
        assertEquals(176, alone)
        assertEquals(alone, LoginColumn.formTop(room = 800, header = 56, form = 400, footer = 150))
    }

    @Test
    fun theFormMovesOnlyToMakeRoom() {
        // Up, off a tall banner.
        assertEquals(100, LoginColumn.formTop(room = 700, header = 56, form = 400, footer = 200))
        // Down, off a tall notice.
        assertEquals(150, LoginColumn.formTop(room = 700, header = 150, form = 400, footer = 30))
    }

    @Test
    fun withoutRoomTheyFollowEachOther() {
        assertEquals(56, LoginColumn.formTop(room = 556, header = 56, form = 400, footer = 100))
    }
}
