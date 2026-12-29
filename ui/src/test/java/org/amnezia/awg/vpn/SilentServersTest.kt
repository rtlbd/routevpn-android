/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentServersTest {
    private val silent = SilentServers()

    @Test
    fun aMarkLastsAnHour() {
        assertFalse(silent.isSilent("a", 1_000L))
        silent.timedOut(silent.begin("a"), 1_000L)
        assertTrue(silent.isSilent("a", 1_000L))
        assertTrue(silent.isSilent("a", 1_000L + 3_599_999L))
        assertFalse(silent.isSilent("b", 1_000L))
        assertFalse(silent.isSilent("a", 1_000L + 3_600_000L))
    }

    @Test
    fun aHandshakeRemovesOnlyItsOwnMark() {
        silent.timedOut(silent.begin("a"), 0L)
        silent.timedOut(silent.begin("b"), 0L)
        silent.answered("a")
        assertFalse(silent.isSilent("a", 1L))
        assertTrue(silent.isSilent("b", 1L))
    }

    @Test
    fun anAttemptFromBeforeForgettingLeavesNoMark() {
        silent.timedOut(silent.begin("a"), 0L)
        val attempt = silent.begin("b")
        silent.forgetAll()
        silent.timedOut(attempt, 1L)
        assertFalse(silent.isSilent("a", 1L))
        assertFalse(silent.isSilent("b", 1L))
        silent.timedOut(silent.begin("b"), 2L)
        assertTrue(silent.isSilent("b", 2L))
    }

    @Test
    fun startingSignOutForgetsThem() {
        val memory = VpnSessionMemory()
        memory.silentServers.timedOut(memory.silentServers.begin("a"), 0L)
        memory.signingOut = false
        assertTrue(memory.silentServers.isSilent("a", 1L))
        memory.signingOut = true
        assertFalse(memory.silentServers.isSilent("a", 1L))
    }
}
