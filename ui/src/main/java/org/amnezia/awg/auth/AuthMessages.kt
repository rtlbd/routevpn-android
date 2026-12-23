/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import android.content.Context
import androidx.annotation.StringRes
import org.amnezia.awg.R
import org.amnezia.awg.ui.ApiErrorMessages

/**
 * Text for the login screens' errors and notices. API outcomes go through the shared
 * [ApiErrorMessages]; checks done on the phone ([InputProblem]) have their own strings in
 * strings_auth.xml.
 */
object AuthMessages {
    @StringRes
    fun forProblem(problem: InputProblem): Int = when (problem) {
        InputProblem.IDENTIFIER_EMPTY -> R.string.auth_error_identifier_empty
        InputProblem.IDENTIFIER_INVALID -> R.string.auth_error_identifier_invalid
        InputProblem.EMAIL_INVALID -> R.string.auth_error_email_invalid
        InputProblem.NAME_EMPTY -> R.string.auth_error_name_empty
        InputProblem.NAME_TOO_LONG -> R.string.auth_error_name_too_long
        InputProblem.PASSWORD_EMPTY -> R.string.auth_error_password_empty
        InputProblem.PASSWORD_SHORT -> R.string.auth_error_password_short
        InputProblem.PASSWORD_MISMATCH -> R.string.auth_error_password_mismatch
        InputProblem.CODE_INVALID -> R.string.auth_error_code_invalid
    }

    @StringRes
    fun forNotice(notice: AuthNotice): Int = when (notice) {
        AuthNotice.SESSION_EXPIRED -> R.string.api_error_session_expired
        AuthNotice.ACCOUNT_DELETED -> R.string.auth_notice_account_deleted
        AuthNotice.EMAIL_HAS_ACCOUNT -> R.string.auth_notice_email_has_account
        AuthNotice.CODE_SENT -> R.string.auth_notice_code_sent
        AuthNotice.PASSWORD_CHANGED -> R.string.auth_notice_password_changed
        AuthNotice.EMAIL_CONFIRMED -> R.string.auth_notice_email_confirmed
    }

    fun text(context: Context, message: AuthMessage): String = when (message) {
        is AuthMessage.Invalid -> context.getString(forProblem(message.problem))
        is AuthMessage.Api -> ApiErrorMessages.message(context, message.result)
    }
}
