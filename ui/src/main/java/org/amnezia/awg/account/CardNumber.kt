/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

/**
 * RouteVPN prepaid (scratch) card numbers: 12 digits, the last one a Damm check digit over the
 * first 11, as the RouteVPN Core makes and checks them (docs/api/core-api.md, "Prepaid cards"). Cards are printed as plain digits; the
 * user may type spaces or dashes, which are stripped, and only the 12 digits are sent. Checking on
 * the phone catches every single-digit typo and every swap of two neighbouring digits before it
 * reaches the server and counts against its rate limit. A card number is a credential: never log it.
 */
object CardNumber {
    const val LENGTH = 12

    /** True if [input] is meant as a card number rather than an email: digits, spaces and dashes only. */
    fun looksLikeCardNumber(input: String): Boolean {
        val trimmed = input.trim()
        return trimmed.isNotEmpty() && trimmed.any { it in '0'..'9' } &&
            trimmed.all { it in '0'..'9' || it == ' ' || it == '-' }
    }

    /** The 12 digits of [input] without spaces or dashes, or null if it is not a valid card number. */
    fun normalize(input: String): String? {
        val digits = input.filterNot { it == ' ' || it == '-' }
        if (digits.length != LENGTH || !digits.all { it in '0'..'9' }) return null
        return if (hasValidCheckDigit(digits)) digits else null
    }

    /** Damm check over a string of ASCII digits: true when the last digit is the check digit of the rest. */
    fun hasValidCheckDigit(digits: String): Boolean {
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return false
        var interim = 0
        for (char in digits) interim = DAMM[interim][char - '0']
        return interim == 0
    }

    /** Groups digits in fours for display, e.g. "1234 5678 9012". */
    fun format(digits: String): String = digits.chunked(4).joinToString(" ")

    /** The standard Damm quasigroup of order 10 (totally anti-symmetric). */
    private val DAMM = arrayOf(
        intArrayOf(0, 3, 1, 7, 5, 9, 8, 6, 4, 2),
        intArrayOf(7, 0, 9, 2, 1, 5, 4, 8, 6, 3),
        intArrayOf(4, 2, 0, 6, 8, 7, 1, 3, 5, 9),
        intArrayOf(1, 7, 5, 0, 9, 8, 3, 4, 2, 6),
        intArrayOf(6, 1, 2, 3, 0, 4, 5, 9, 7, 8),
        intArrayOf(3, 6, 7, 4, 2, 0, 9, 5, 8, 1),
        intArrayOf(5, 8, 6, 9, 7, 2, 0, 1, 3, 4),
        intArrayOf(8, 9, 4, 5, 3, 6, 2, 0, 1, 7),
        intArrayOf(9, 4, 3, 8, 6, 1, 7, 2, 0, 5),
        intArrayOf(2, 5, 8, 1, 4, 3, 6, 7, 9, 0),
    )
}
