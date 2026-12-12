/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

/**
 * RouteVPN prepaid (scratch) card numbers: 12 digits, the last one a Luhn check digit
 * (docs/api/backend-prompt.md, "Prepaid cards"). Checking on the phone catches typos before they
 * reach the server and count against its rate limit. A card number is a credential: never log it.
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

    /** Luhn (mod 10) check over a string of ASCII digits. */
    fun hasValidCheckDigit(digits: String): Boolean {
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return false
        var sum = 0
        for ((index, char) in digits.reversed().withIndex()) {
            var digit = char - '0'
            if (index % 2 == 1) {
                digit *= 2
                if (digit > 9) digit -= 9
            }
            sum += digit
        }
        return sum % 10 == 0
    }

    /** Groups digits in fours for display, e.g. "1234 5678 9012". */
    fun format(digits: String): String = digits.chunked(4).joinToString(" ")
}
