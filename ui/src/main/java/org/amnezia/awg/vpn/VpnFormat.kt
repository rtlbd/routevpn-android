/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Formatting for the VPN screen that needs no Android types (JVM-tested). */
object VpnFormat {
    /**
     * "11 Jan 2027" for an ISO-8601 time (`2027-01-11T00:00:00Z`) or date (`2027-01-11`) from the
     * API, in [zone]; null if it is missing or cannot be read.
     */
    fun date(iso: String?, locale: Locale, zone: ZoneId): String? {
        val text = iso?.trim().orEmpty()
        if (text.isEmpty()) return null
        val date = try {
            OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDate()
        } catch (e: DateTimeException) {
            try {
                LocalDate.parse(text)
            } catch (e: DateTimeException) {
                return null
            }
        }
        return DateTimeFormatter.ofPattern("d MMM yyyy", locale).format(date)
    }

    /** "monthly" -> "Monthly", "half_year" -> "Half year"; null for a missing plan. */
    fun planName(plan: String?, locale: Locale): String? {
        val text = plan?.trim()?.replace('_', ' ')?.replace('-', ' ').orEmpty()
        if (text.isEmpty()) return null
        return text.replaceFirstChar { it.titlecase(locale) }
    }

    /** "00:12:45" for an elapsed time. */
    fun duration(elapsedMillis: Long, locale: Locale): String {
        val seconds = (elapsedMillis / 1000).coerceAtLeast(0)
        return String.format(locale, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
}
