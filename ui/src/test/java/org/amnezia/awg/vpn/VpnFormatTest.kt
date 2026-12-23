/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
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
        val bengali = VpnFormat.date("2027-01-11T00:00:00Z", Locale("bn"), utc).orEmpty()
        assertTrue(bengali, bengali.startsWith("১১ ") && bengali.endsWith(" ২০২৭"))
        assertNull(VpnFormat.date(null, Locale.ENGLISH, utc))
        assertNull(VpnFormat.date(" ", Locale.ENGLISH, utc))
        assertNull(VpnFormat.date("next tuesday", Locale.ENGLISH, utc))
    }

    @Test
    fun daysLeftCountsCalendarDaysInTheZone() {
        val today = LocalDate.of(2027, 1, 19)
        assertEquals(3L, VpnFormat.daysLeft("2027-01-22T00:00:00Z", today, utc))
        // Still the 21st in New York.
        assertEquals(2L, VpnFormat.daysLeft("2027-01-22T02:00:00Z", today, ZoneId.of("America/New_York")))
        assertEquals(0L, VpnFormat.daysLeft("2027-01-19", today, utc))
        assertEquals(-1L, VpnFormat.daysLeft("2027-01-18", today, utc))
        assertNull(VpnFormat.daysLeft(null, today, utc))
        assertNull(VpnFormat.daysLeft("soon", today, utc))
    }

    @Test
    fun dataSize() {
        fun size(bytes: Long) = VpnFormat.dataSize(bytes, Locale.ENGLISH).toString()
        assertEquals("0 KB", size(0))
        assertEquals("0 KB", size(-1))
        assertEquals("0.4 KB", size(400))
        assertEquals("12.4 MB", size(12_400_000))
        assertEquals("86 MB", size(86_000_000))
        assertEquals("120 MB", size(119_600_000))
        assertEquals("999 KB", size(999_400))
        // Never "1000 KB".
        assertEquals("1 MB", size(999_600))
        assertEquals("1.2 GB", size(1_200_000_000))
        assertEquals("5000 TB", size(5_000_000_000_000_000))
        assertEquals("12,4", VpnFormat.dataSize(12_400_000, Locale.GERMANY).value)
    }

    @Test
    fun duration() {
        assertEquals("00:12:45", VpnFormat.duration(765_000, Locale.ENGLISH))
        assertEquals("26:00:01", VpnFormat.duration(93_601_000, Locale.ENGLISH))
        assertEquals("00:00:00", VpnFormat.duration(-5, Locale.ENGLISH))
    }
}
