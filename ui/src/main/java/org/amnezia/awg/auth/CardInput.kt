/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import org.amnezia.awg.account.CardNumber

/**
 * How the login field treats a card number while it is typed: digits are grouped in fours
 * ("1234 5678 9012"). The same field takes emails, and an email may start with digits, so the
 * spaces added here are taken out again as soon as the text stops being a card number.
 * Plain Kotlin. Never log the text: a card number is a credential.
 */
object CardInput {
    /** Fewer digits than this may just as well be the start of an email. */
    private const val MIN_DIGITS = 4

    /** New text of the field and where its cursor goes. */
    data class Edit(val text: String, val cursor: Int) {
        override fun toString() = "Edit(cursor=$cursor)"
    }

    /** True once [text] should be shown as a card number (icon and label). */
    fun isCard(text: String): Boolean =
        CardNumber.looksLikeCardNumber(text) && text.count { it in '0'..'9' } >= MIN_DIGITS

    /**
     * The field after a change, or null if [text] can stay as it is. [wasCard] is [isCard] of the
     * text before the change. Text with a dash is left alone: it may become an email such as
     * `2024-rahim@example.com`, and a removed dash could not be put back.
     */
    fun edit(text: String, cursor: Int, wasCard: Boolean): Edit? {
        val before = text.take(cursor.coerceIn(0, text.length))
        val edit = when {
            CardNumber.looksLikeCardNumber(text) -> {
                if ('-' in text) return null
                val digitsBefore = before.count { it != ' ' }
                Edit(CardNumber.format(text.filterNot { it == ' ' }), digitsBefore + (digitsBefore - 1).coerceAtLeast(0) / 4)
            }
            wasCard -> Edit(text.filterNot { it == ' ' }, before.count { it != ' ' })
            else -> return null
        }
        return edit.takeIf { it.text != text }
    }
}
