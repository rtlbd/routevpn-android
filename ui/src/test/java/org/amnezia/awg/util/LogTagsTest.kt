/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LogTagsTest {
    @Test
    fun appTagsAreShownAsRouteVpn() {
        assertEquals(
            "05-26 11:02:36.886  5689  5701 D RouteVPN/GoBackend: Bringing tunnel up",
            LogTags.forDisplay("05-26 11:02:36.886  5689  5701 D AmneziaWG/GoBackend: Bringing tunnel up"),
        )
        // The Go engine logs under the tunnel's name.
        assertEquals(
            "12-13 08:00:00.001 10123 10140 I RouteVPN/RouteVPN: Handshake did complete",
            LogTags.forDisplay("12-13 08:00:00.001 10123 10140 I AmneziaWG/RouteVPN: Handshake did complete"),
        )
    }

    @Test
    fun lineWithUidColumn() {
        assertEquals(
            "05-26 11:02:36.886 u0_a123  5689  5689 W RouteVPN/Account: Could not read",
            LogTags.forDisplay("05-26 11:02:36.886 u0_a123  5689  5689 W AmneziaWG/Account: Could not read"),
        )
    }

    @Test
    fun onlyTheTagChanges() {
        assertEquals(
            "05-26 11:02:36.886  5689  5689 E RouteVPN/Stacktrace: tag AmneziaWG/Other mentioned",
            LogTags.forDisplay("05-26 11:02:36.886  5689  5689 E AmneziaWG/Stacktrace: tag AmneziaWG/Other mentioned"),
        )
        // Messages of other tags, and continuation lines, are left alone.
        val other = "05-26 11:02:36.886  5689  5689 D ActivityManager: started AmneziaWG/x"
        assertEquals(other, LogTags.forDisplay(other))
        val continuation = "\tat org.amnezia.awg.backend.GoBackend.setState(GoBackend.java:1) AmneziaWG/"
        assertEquals(continuation, LogTags.forDisplay(continuation))
    }

    @Test
    fun linesWithoutTheTagAreReturnedAsIs() {
        val line = "05-26 11:02:36.886  5689  5689 D AndroidRuntime: CheckJNI is OFF."
        assertSame(line, LogTags.forDisplay(line))
    }
}
