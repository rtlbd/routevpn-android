/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

class VpnFormatTest {
    private val utc: ZoneId = ZoneOffset.UTC

    @Test
    fun dateFromApiTimestampsAndDates() {
        assertEquals("11 Jan 2027", VpnFormat.date("2027-01-11T00:00:00Z", Locale.ENGLISH, utc))
        assertEquals("2 Dec 2026", VpnFormat.date("2026-12-02T10:30:00+00:00", Locale.ENGLISH, utc))
        assertEquals("2 Dec 2026", VpnFormat.date("2026-12-02", Locale.ENGLISH, utc))
        // Shown in the phone's time zone.
        assertEquals("10 Jan 2027", VpnFormat.date("2027-01-11T02:00:00Z", Locale.ENGLISH, ZoneId.of("America/New_York")))
        assertNull(VpnFormat.date(null, Locale.ENGLISH, utc))
        assertNull(VpnFormat.date(" ", Locale.ENGLISH, utc))
        assertNull(VpnFormat.date("next tuesday", Locale.ENGLISH, utc))
    }

    @Test
    fun planName() {
        assertEquals("Monthly", VpnFormat.planName("monthly", Locale.ENGLISH))
        assertEquals("Half year", VpnFormat.planName("half_year", Locale.ENGLISH))
        assertNull(VpnFormat.planName(null, Locale.ENGLISH))
        assertNull(VpnFormat.planName("  ", Locale.ENGLISH))
    }

    @Test
    fun duration() {
        assertEquals("00:12:45", VpnFormat.duration(765_000, Locale.ENGLISH))
        assertEquals("26:00:01", VpnFormat.duration(93_601_000, Locale.ENGLISH))
        assertEquals("00:00:00", VpnFormat.duration(-5, Locale.ENGLISH))
    }
}
