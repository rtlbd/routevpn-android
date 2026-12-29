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
        silent.answered("x", listOf(silent.begin("a")), 1_000L)
        assertTrue(silent.isSilent("a", 1_000L))
        assertTrue(silent.isSilent("a", 1_000L + 3_599_999L))
        assertFalse(silent.isSilent("b", 1_000L))
        assertFalse(silent.isSilent("a", 1_000L + 3_600_000L))
    }

    @Test
    fun silenceAloneIsNoEvidence() {
        silent.begin("a")
        assertFalse(silent.isSilent("a", 1L))
    }

    @Test
    fun aHandshakeRemovesOnlyItsOwnMark() {
        silent.answered("x", listOf(silent.begin("a"), silent.begin("b")), 0L)
        silent.answered("a", emptyList(), 1L)
        assertFalse(silent.isSilent("a", 1L))
        assertTrue(silent.isSilent("b", 1L))
    }

    @Test
    fun aServerThatAnsweredInTheSecondRoundIsNotMarked() {
        silent.answered("a", listOf(silent.begin("a"), silent.begin("b")), 0L)
        assertFalse(silent.isSilent("a", 1L))
        assertTrue(silent.isSilent("b", 1L))
    }

    @Test
    fun anAttemptFromBeforeForgettingLeavesNoMark() {
        silent.answered("x", listOf(silent.begin("a")), 0L)
        val attempt = silent.begin("b")
        silent.forgetAll()
        silent.answered("x", listOf(attempt, silent.begin("c")), 1L)
        assertFalse(silent.isSilent("a", 1L))
        assertFalse(silent.isSilent("b", 1L))
        assertTrue(silent.isSilent("c", 1L))
    }

    @Test
    fun startingSignOutForgetsThem() {
        val memory = VpnSessionMemory()
        memory.silentServers.answered("x", listOf(memory.silentServers.begin("a")), 0L)
        memory.signingOut = false
        assertTrue(memory.silentServers.isSilent("a", 1L))
        memory.signingOut = true
        assertFalse(memory.silentServers.isSilent("a", 1L))
    }
}
