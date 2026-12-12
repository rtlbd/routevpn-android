/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import org.amnezia.awg.account.CardNumber

/** Something the user typed that is refused on the phone, before any request. */
enum class InputProblem {
    IDENTIFIER_EMPTY,
    IDENTIFIER_INVALID,
    EMAIL_INVALID,
    NAME_EMPTY,
    NAME_TOO_LONG,
    PASSWORD_EMPTY,
    PASSWORD_SHORT,
    PASSWORD_MISMATCH,
    CODE_INVALID,
}

/** What the login field (step 1) holds. */
sealed interface Identifier {
    /** A well-formed email, trimmed and lower-cased. */
    data class Email(val email: String) : Identifier

    /**
     * Digits meant as a prepaid card number. [valid] is false when it is not 12 digits or fails
     * its check digit. Never log [input]: a card number is a credential.
     */
    class Card(val input: String, val valid: Boolean) : Identifier {
        override fun toString() = "Card(valid=$valid)"
    }

    data class Invalid(val problem: InputProblem) : Identifier
}

/**
 * Input checks of the login, registration and reset screens, the same rules as the RouteVPN Core
 * (docs/api/core-api.md): new passwords at least 12 characters, 6-digit codes, 12-digit card
 * numbers with a Damm check digit. Plain Kotlin.
 */
object AuthValidator {
    const val PASSWORD_MIN_LENGTH = 12
    const val CODE_LENGTH = 6
    const val NAME_MAX_LENGTH = 100
    private const val EMAIL_MAX_LENGTH = 254
    private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    /** Step 1: an email, a card number, or a problem to show under the field. */
    fun identifier(input: String): Identifier {
        val trimmed = input.trim()
        return when {
            trimmed.isEmpty() -> Identifier.Invalid(InputProblem.IDENTIFIER_EMPTY)
            CardNumber.looksLikeCardNumber(trimmed) -> Identifier.Card(trimmed, CardNumber.normalize(trimmed) != null)
            '@' in trimmed -> email(trimmed)?.let { Identifier.Email(it) } ?: Identifier.Invalid(InputProblem.EMAIL_INVALID)
            else -> Identifier.Invalid(InputProblem.IDENTIFIER_INVALID)
        }
    }

    /** The trimmed, lower-cased email, or null if [input] is not a well-formed email. */
    fun email(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.length > EMAIL_MAX_LENGTH || !EMAIL.matches(trimmed)) return null
        return trimmed.lowercase()
    }

    fun emailProblem(input: String): InputProblem? = if (email(input) == null) InputProblem.EMAIL_INVALID else null

    fun nameProblem(input: String): InputProblem? {
        val trimmed = input.trim()
        return when {
            trimmed.isEmpty() -> InputProblem.NAME_EMPTY
            trimmed.length > NAME_MAX_LENGTH -> InputProblem.NAME_TOO_LONG
            else -> null
        }
    }

    /** Sign-in: any non-empty password (the server decides whether it is right). */
    fun signInPasswordProblem(password: String): InputProblem? =
        if (password.isEmpty()) InputProblem.PASSWORD_EMPTY else null

    /** A new password (registration, reset). Not trimmed: spaces are part of a password. */
    fun newPasswordProblem(password: String): InputProblem? = when {
        password.isEmpty() -> InputProblem.PASSWORD_EMPTY
        password.codePointCount(0, password.length) < PASSWORD_MIN_LENGTH -> InputProblem.PASSWORD_SHORT
        else -> null
    }

    fun confirmProblem(password: String, confirmation: String): InputProblem? =
        if (password != confirmation) InputProblem.PASSWORD_MISMATCH else null

    /** The 6 digits of an emailed code (spaces removed), or null. */
    fun code(input: String): String? {
        val digits = input.filterNot { it.isWhitespace() }
        return if (digits.length == CODE_LENGTH && digits.all { it in '0'..'9' }) digits else null
    }
}
