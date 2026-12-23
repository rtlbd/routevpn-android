/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.amnezia.awg.account.AccountRepository
import org.amnezia.awg.account.OtpPurpose
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.IdentifyResponse
import org.amnezia.awg.account.session.AccountUser

/** The calls the login screens make. [AccountRepository] in the app ([RepositoryAuthBackend]), a fake in tests. */
interface AuthBackend {
    suspend fun identify(email: String): ApiResult<IdentifyResponse>
    suspend fun signIn(email: String, password: String): ApiResult<AccountUser>
    suspend fun signInWithCard(input: String): ApiResult<AccountUser>
    suspend fun register(email: String, password: String, name: String): ApiResult<Unit>
    /** Keeps the form for [verifyEmail] without a request: the address is registered but not confirmed. */
    fun rememberRegistration(email: String, password: String, name: String)
    /** Null: the address is confirmed, but the account signs in with its password. */
    suspend fun verifyEmail(email: String, code: String): ApiResult<AccountUser?>
    suspend fun resendOtp(email: String, purpose: OtpPurpose): ApiResult<Unit>
    suspend fun forgotPassword(email: String): ApiResult<Unit>
    suspend fun resetPassword(email: String, code: String, newPassword: String): ApiResult<Unit>
}

class RepositoryAuthBackend(private val repository: AccountRepository) : AuthBackend {
    override suspend fun identify(email: String) = repository.identify(email)
    override suspend fun signIn(email: String, password: String) = repository.signIn(email, password)
    override suspend fun signInWithCard(input: String) = repository.signInWithCard(input)
    override suspend fun register(email: String, password: String, name: String) = repository.register(email, password, name)
    override fun rememberRegistration(email: String, password: String, name: String) =
        repository.rememberRegistration(email, password, name)
    override suspend fun verifyEmail(email: String, code: String) = repository.verifyEmail(email, code)
    override suspend fun resendOtp(email: String, purpose: OtpPurpose) = repository.resendOtp(email, purpose)
    override suspend fun forgotPassword(email: String) = repository.forgotPassword(email)
    override suspend fun resetPassword(email: String, code: String, newPassword: String) =
        repository.resetPassword(email, code, newPassword)
}

/** One login screen. Holds no password, code or card number. */
sealed interface AuthScreen {
    /** Step 1 (Main/CardError designs). [prefill] is an email to put in the field. */
    data class Identify(val prefill: String = "") : AuthScreen

    /** Step 2 for an existing, verified email (Password design). */
    data class Password(val email: String) : AuthScreen

    /** Create an account (Register design). [email] has none yet; empty when opened with "Sign up". */
    data class Register(val email: String) : AuthScreen

    /** 6-digit code to confirm the email (Otp design). */
    data class VerifyEmail(val email: String) : AuthScreen

    /** Ask for a reset code (Forgot design). */
    data class Forgot(val email: String) : AuthScreen

    /** Code plus new password (Reset design). */
    data class Reset(val email: String) : AuthScreen
}

/** The field an error belongs to; errors without a field are shown above the main button. */
enum class AuthField { IDENTIFIER, NAME, EMAIL, PASSWORD, CONFIRM, CODE }

sealed interface AuthMessage {
    /** Refused on the phone, before any request. */
    data class Invalid(val problem: InputProblem) : AuthMessage

    /** A failed request (never a success); shown through `ApiErrorMessages`. */
    data class Api(val result: ApiResult<*>) : AuthMessage
}

data class AuthError(val field: AuthField?, val message: AuthMessage)

/** Information (not an error) shown on a screen. */
enum class AuthNotice {
    /** The server ended the session (refresh token refused); the VPN may still be running. */
    SESSION_EXPIRED,
    ACCOUNT_DELETED,
    CODE_SENT,

    /** "Sign up" with an address that already has an account. */
    EMAIL_HAS_ACCOUNT,
    PASSWORD_CHANGED,

    /** The code confirmed the address; the account signs in with its password. */
    EMAIL_CONFIRMED,
}

data class AuthState(
    val screen: AuthScreen = AuthScreen.Identify(),
    /** A request is running: buttons are disabled. */
    val busy: Boolean = false,
    val errors: List<AuthError> = emptyList(),
    val notice: AuthNotice? = null,
    /** When the last code was sent (the flow's clock), for the "Resend code in 0:42" countdown. */
    val codeSentAt: Long? = null,
    /** Signed in: open the VPN screen. */
    val signedIn: Boolean = false,
) {
    fun errorFor(field: AuthField): AuthError? = errors.firstOrNull { it.field == field }

    /** The error shown above the main button: one without a field. */
    val generalError: AuthError?
        get() = errors.firstOrNull { it.field == null }
}

/**
 * The two-step login and its side paths (registration, email code, password reset) as plain
 * Kotlin: validation before any request, one request at a time, error codes to screens and fields.
 * The Android layer (AuthViewModel, fragments) only renders [state] and forwards input.
 *
 * Passwords, codes and card numbers are passed straight to [backend] and never kept or logged.
 * [clock] returns milliseconds from a monotonic clock (SystemClock.elapsedRealtime in the app).
 */
class AuthFlow(
    private val backend: AuthBackend,
    private val clock: () -> Long,
) {
    private val mutableState = MutableStateFlow(AuthState())
    val state: StateFlow<AuthState> = mutableState.asStateFlow()

    private val stack = ArrayDeque<AuthScreen>().apply { add(AuthScreen.Identify()) }
    private var started = false

    /** Increases on every screen change, so a late answer for a screen the user left is dropped. */
    private var generation = 0

    /** First call wins (later ones, e.g. after rotation, do nothing). [reason] is a `Navigation.REASON_*` value. */
    fun start(email: String?, reason: String?) {
        if (started) return
        started = true
        val notice = when (reason) {
            REASON_SESSION_EXPIRED -> AuthNotice.SESSION_EXPIRED
            REASON_ACCOUNT_DELETED -> AuthNotice.ACCOUNT_DELETED
            else -> null
        }
        reset(AuthScreen.Identify(email?.trim().orEmpty()), notice)
    }

    // Step 1

    suspend fun submitIdentifier(input: String) {
        if (busy()) return
        when (val identifier = AuthValidator.identifier(input)) {
            is Identifier.Invalid -> fail(AuthField.IDENTIFIER, identifier.problem)
            is Identifier.Card ->
                if (!identifier.valid) {
                    failApi(AuthField.IDENTIFIER, ApiResult.Failure(0, ErrorCodes.INVALID_CARD_FORMAT, null))
                } else {
                    request { backend.signInWithCard(identifier.input) }?.let { result ->
                        when (result) {
                            is ApiResult.Success -> signedIn()
                            else -> failApi(AuthField.IDENTIFIER, result)
                        }
                    }
                }
            is Identifier.Email -> {
                val email = identifier.email
                val result = request { backend.identify(email) } ?: return
                when {
                    result !is ApiResult.Success -> failApi(AuthField.IDENTIFIER, result)
                    !result.value.exists -> push(AuthScreen.Register(email))
                    result.value.emailVerified -> push(AuthScreen.Password(email))
                    else -> openVerification(email, sendCode = true)
                }
            }
        }
    }

    /** "Sign up" on step 1: the registration form with an empty email. */
    fun openRegister() {
        current<AuthScreen.Identify>() ?: return
        push(AuthScreen.Register(""))
    }

    // Step 2

    suspend fun submitPassword(password: String) {
        val screen = current<AuthScreen.Password>() ?: return
        if (busy()) return
        AuthValidator.signInPasswordProblem(password)?.let { return fail(AuthField.PASSWORD, it) }
        when (val result = request { backend.signIn(screen.email, password) } ?: return) {
            is ApiResult.Success -> signedIn()
            is ApiResult.Failure -> when (result.code) {
                ErrorCodes.INVALID_CREDENTIALS -> failApi(AuthField.PASSWORD, result)
                else -> failApi(null, result)
            }
            else -> failApi(null, result)
        }
    }

    fun openForgot() {
        val screen = current<AuthScreen.Password>() ?: return
        push(AuthScreen.Forgot(screen.email))
    }

    // Registration and email code

    suspend fun submitRegistration(name: String, email: String, password: String, confirmation: String) {
        val screen = current<AuthScreen.Register>() ?: return
        if (busy()) return
        val errors = listOfNotNull(
            AuthValidator.nameProblem(name)?.let { AuthError(AuthField.NAME, AuthMessage.Invalid(it)) },
            AuthValidator.emailProblem(email)?.let { AuthError(AuthField.EMAIL, AuthMessage.Invalid(it)) },
            AuthValidator.newPasswordProblem(password)?.let { AuthError(AuthField.PASSWORD, AuthMessage.Invalid(it)) },
            AuthValidator.confirmProblem(password, confirmation)?.let { AuthError(AuthField.CONFIRM, AuthMessage.Invalid(it)) },
        )
        if (errors.isNotEmpty()) return mutableState.update { it.copy(errors = errors) }
        val normalized = requireNotNull(AuthValidator.email(email)) { "validated above" }
        // Step 1 already asked about its own address. Any other one is checked first: for an address
        // with an account the Core answers "accepted" but e-mails no code (see below).
        if (normalized != screen.email) {
            val known = request { backend.identify(normalized) } ?: return
            when {
                known !is ApiResult.Success -> return failApi(null, known)
                !known.value.exists -> Unit
                known.value.emailVerified -> return openPassword(normalized, AuthNotice.EMAIL_HAS_ACCOUNT)
                else -> {
                    // The code then sets the password typed here, as after a first registration.
                    backend.rememberRegistration(normalized, password, name.trim())
                    return openVerification(normalized, sendCode = true)
                }
            }
        }
        when (val result = request { backend.register(normalized, password, name.trim()) } ?: return) {
            // The Core answers the same for an address that already has an account (it e-mails
            // the owner instead), so the code screen opens either way.
            is ApiResult.Success -> openVerification(normalized, sendCode = false)
            else -> failApi(null, result)
        }
    }

    suspend fun submitCode(input: String) {
        val screen = current<AuthScreen.VerifyEmail>() ?: return
        if (busy()) return
        val code = AuthValidator.code(input) ?: return fail(AuthField.CODE, InputProblem.CODE_INVALID)
        when (val result = request { backend.verifyEmail(screen.email, code) } ?: return) {
            is ApiResult.Success -> if (result.value != null) {
                signedIn()
            } else {
                openPassword(screen.email, AuthNotice.EMAIL_CONFIRMED)
            }
            else -> failApi(codeField(result), result)
        }
    }

    /** Seconds until "Resend code" works again on the code and reset screens; 0 when it does. */
    fun resendSecondsLeft(): Int {
        val sentAt = mutableState.value.codeSentAt ?: return 0
        val left = RESEND_INTERVAL_MILLIS - (clock() - sentAt)
        return if (left <= 0) 0 else ((left + 999) / 1000).toInt()
    }

    /** "Resend code" on the code screen (email verification) or the reset screen (password reset). */
    suspend fun resendCode() {
        val (email, purpose) = when (val screen = mutableState.value.screen) {
            is AuthScreen.VerifyEmail -> screen.email to OtpPurpose.VERIFY_EMAIL
            is AuthScreen.Reset -> screen.email to OtpPurpose.RESET_PASSWORD
            else -> return
        }
        if (busy() || resendSecondsLeft() > 0) return
        when (val result = request { backend.resendOtp(email, purpose) } ?: return) {
            is ApiResult.Success -> mutableState.update { it.copy(codeSentAt = clock(), notice = AuthNotice.CODE_SENT) }
            else -> failApi(null, result)
        }
    }

    // Password reset

    suspend fun submitForgot(email: String) {
        current<AuthScreen.Forgot>() ?: return
        if (busy()) return
        val normalized = AuthValidator.email(email) ?: return fail(AuthField.EMAIL, InputProblem.EMAIL_INVALID)
        when (val result = request { backend.forgotPassword(normalized) } ?: return) {
            is ApiResult.Success -> push(AuthScreen.Reset(normalized), codeSentAt = clock())
            else -> failApi(null, result)
        }
    }

    suspend fun submitReset(code: String, password: String, confirmation: String) {
        val screen = current<AuthScreen.Reset>() ?: return
        if (busy()) return
        val digits = AuthValidator.code(code)
        val errors = listOfNotNull(
            if (digits == null) AuthError(AuthField.CODE, AuthMessage.Invalid(InputProblem.CODE_INVALID)) else null,
            AuthValidator.newPasswordProblem(password)?.let { AuthError(AuthField.PASSWORD, AuthMessage.Invalid(it)) },
            AuthValidator.confirmProblem(password, confirmation)?.let { AuthError(AuthField.CONFIRM, AuthMessage.Invalid(it)) },
        )
        if (errors.isNotEmpty() || digits == null) return mutableState.update { it.copy(errors = errors) }
        when (val result = request { backend.resetPassword(screen.email, digits, password) } ?: return) {
            is ApiResult.Success -> {
                // Back to the password step for this email, with the old screens below it.
                while (stack.size > 1 && stack.last() != AuthScreen.Password(screen.email)) stack.removeLast()
                if (stack.last() != AuthScreen.Password(screen.email)) stack.addLast(AuthScreen.Password(screen.email))
                show(notice = AuthNotice.PASSWORD_CHANGED)
            }
            else -> failApi(codeField(result), result)
        }
    }

    // Navigation

    /** "Change" / "Change it" / "Log in" links: back to step 1 with [AuthScreen]'s email filled in. */
    fun changeEmail() {
        val email = when (val screen = mutableState.value.screen) {
            is AuthScreen.Identify -> return
            is AuthScreen.Password -> screen.email
            is AuthScreen.Register -> screen.email
            is AuthScreen.VerifyEmail -> screen.email
            is AuthScreen.Forgot -> screen.email
            is AuthScreen.Reset -> screen.email
        }
        reset(AuthScreen.Identify(email), null)
    }

    /** System back or the arrow. False on step 1: the caller closes the screen. */
    fun back(): Boolean {
        if (stack.size <= 1) return false
        stack.removeLast()
        show()
        return true
    }

    /** The user typed in [field]: its error goes away (the general error stays). */
    fun clearError(field: AuthField) {
        mutableState.update { state ->
            if (state.errors.none { it.field == field }) state else state.copy(errors = state.errors.filterNot { it.field == field })
        }
    }

    // Internals

    /** The password step for [email], with step 1 (that email filled in) below it. */
    private fun openPassword(email: String, notice: AuthNotice) {
        reset(AuthScreen.Identify(email), null)
        push(AuthScreen.Password(email))
        mutableState.update { it.copy(notice = notice) }
    }

    private suspend fun openVerification(email: String, sendCode: Boolean) {
        if (!sendCode) return push(AuthScreen.VerifyEmail(email), codeSentAt = clock())
        // The code screen opens even if sending fails; "Resend code" is then available at once.
        val result = request { backend.resendOtp(email, OtpPurpose.VERIFY_EMAIL) } ?: return
        if (result is ApiResult.Success) {
            push(AuthScreen.VerifyEmail(email), codeSentAt = clock())
        } else {
            push(AuthScreen.VerifyEmail(email))
            failApi(null, result)
        }
    }

    private fun codeField(result: ApiResult<*>): AuthField? =
        if (result is ApiResult.Failure && result.code == ErrorCodes.INVALID_LOGIN_CODE) AuthField.CODE
        else null

    private inline fun <reified T : AuthScreen> current(): T? = mutableState.value.screen as? T

    private fun busy() = mutableState.value.busy

    /**
     * Runs one request with the buttons disabled; an unexpected exception becomes
     * [ApiResult.UnexpectedResponse]. Returns null when the user left the screen
     * meanwhile (the answer no longer applies), except that a started session is always kept.
     */
    private suspend fun <T> request(call: suspend () -> ApiResult<T>): ApiResult<T>? {
        val requestGeneration = generation
        mutableState.update { it.copy(busy = true, errors = emptyList(), notice = null) }
        val result = try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // E.g. the device id store could not be read: an error message, never a crash.
            ApiResult.UnexpectedResponse(null, e)
        } finally {
            if (generation == requestGeneration) mutableState.update { it.copy(busy = false) }
        }
        if (generation != requestGeneration) {
            if (result is ApiResult.Success && result.value is AccountUser) signedIn()
            return null
        }
        return result
    }

    private fun signedIn() = mutableState.update { it.copy(busy = false, errors = emptyList(), signedIn = true) }

    private fun fail(field: AuthField?, problem: InputProblem) =
        mutableState.update { it.copy(errors = listOf(AuthError(field, AuthMessage.Invalid(problem)))) }

    private fun failApi(field: AuthField?, result: ApiResult<*>) {
        require(result !is ApiResult.Success) { "not a failure" }
        mutableState.update { it.copy(errors = listOf(AuthError(field, AuthMessage.Api(result)))) }
    }

    private fun push(screen: AuthScreen, codeSentAt: Long? = null) {
        stack.addLast(screen)
        show(codeSentAt = codeSentAt)
    }

    private fun reset(screen: AuthScreen, notice: AuthNotice?) {
        stack.clear()
        stack.addLast(screen)
        show(notice = notice)
    }

    private fun show(notice: AuthNotice? = null, codeSentAt: Long? = null) {
        generation++
        mutableState.update {
            it.copy(screen = stack.last(), busy = false, errors = emptyList(), notice = notice, codeSentAt = codeSentAt)
        }
    }

    companion object {
        const val RESEND_INTERVAL_MILLIS = 60_000L

        // Same values as Navigation.REASON_*; repeated here so this class stays free of Android types.
        const val REASON_SESSION_EXPIRED = "session_expired"
        const val REASON_ACCOUNT_DELETED = "account_deleted"
    }
}
