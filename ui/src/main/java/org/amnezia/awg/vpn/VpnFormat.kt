/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.vpn

import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Formatting for the VPN screen that needs no Android types (JVM-tested). */
object VpnFormat {
    /**
     * "11 Jan 2027" for an ISO-8601 time (`2027-01-11T00:00:00Z`) or date (`2027-01-11`) from the
     * API, in [zone]; null if it is missing or cannot be read.
     */
    fun date(iso: String?, locale: Locale, zone: ZoneId): String? =
        localDate(iso, zone)?.let {
            // The locale alone translates the month but keeps Latin digits.
            DateTimeFormatter.ofPattern("d MMM yyyy", locale).withDecimalStyle(DecimalStyle.of(locale)).format(it)
        }

    /**
     * Calendar days from [today] to the API time [iso] in [zone]: 0 when it is today, negative when
     * it has passed; null if it is missing or cannot be read.
     */
    fun daysLeft(iso: String?, today: LocalDate, zone: ZoneId): Long? =
        localDate(iso, zone)?.let { ChronoUnit.DAYS.between(today, it) }

    private fun localDate(iso: String?, zone: ZoneId): LocalDate? {
        val text = iso?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDate()
        } catch (e: DateTimeException) {
            try {
                LocalDate.parse(text)
            } catch (e: DateTimeException) {
                null
            }
        }
    }

    /** An amount of data, split so that the unit can be drawn smaller: "12.4" and "MB". */
    data class DataSize(val value: String, val unit: String) {
        override fun toString() = "$value $unit"
    }

    /** Decimal units from KB up; one decimal below 100 (none when it is 0): "0.4 KB", "86 MB", "120 GB". */
    fun dataSize(bytes: Long, locale: Locale): DataSize {
        var amount = bytes.coerceAtLeast(0) / 1000.0
        var unit = 0
        // 999.5 would be written as "1000".
        while (amount >= 999.5 && unit < DATA_UNITS.lastIndex) {
            amount /= 1000
            unit++
        }
        val format = DecimalFormat(if (amount < 99.95) "0.#" else "0", DecimalFormatSymbols.getInstance(locale))
        format.roundingMode = RoundingMode.HALF_UP
        return DataSize(format.format(amount), DATA_UNITS[unit])
    }

    private val DATA_UNITS = listOf("KB", "MB", "GB", "TB")

    /** "00:12:45" for an elapsed time. */
    fun duration(elapsedMillis: Long, locale: Locale): String {
        val seconds = (elapsedMillis / 1000).coerceAtLeast(0)
        return String.format(locale, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    }
}
