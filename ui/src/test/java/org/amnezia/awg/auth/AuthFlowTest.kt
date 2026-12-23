/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.amnezia.awg.account.OtpPurpose
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.api.IdentifyResponse
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Records calls; answers what the test sets. */
private class FakeAuthBackend : AuthBackend {
    val calls = mutableListOf<String>()
    var identify: ApiResult<IdentifyResponse> = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = true))
    var signIn: ApiResult<AccountUser> = ApiResult.Success(USER)
    var card: ApiResult<AccountUser> = ApiResult.Success(USER.copy(kind = AccountKind.CARD, email = null))
    var register: ApiResult<Unit> = ApiResult.Success(Unit)
    var verify: ApiResult<AccountUser?> = ApiResult.Success(USER)
    var resend: ApiResult<Unit> = ApiResult.Success(Unit)
    var forgot: ApiResult<Unit> = ApiResult.Success(Unit)
    var reset: ApiResult<Unit> = ApiResult.Success(Unit)

    /** When set, the next call waits for it (to look at the state while a request runs). */
    var gate: CompletableDeferred<Unit>? = null

    private suspend fun <T> answer(call: String, result: ApiResult<T>): ApiResult<T> {
        calls += call
        gate?.let {
            gate = null
            it.await()
        }
        return result
    }

    override suspend fun identify(email: String) = answer("identify $email", identify)
    override suspend fun signIn(email: String, password: String) = answer("signIn $email", signIn)
    override suspend fun signInWithCard(input: String) = answer("card", card)
    override suspend fun register(email: String, password: String, name: String) = answer("register $email $name", register)
    override fun rememberRegistration(email: String, password: String, name: String) {
        calls += "remember $email $name"
    }

    override suspend fun verifyEmail(email: String, code: String) = answer("verify $email $code", verify)
    override suspend fun resendOtp(email: String, purpose: OtpPurpose) = answer("resend $email $purpose", resend)
    override suspend fun forgotPassword(email: String) = answer("forgot $email", forgot)
    override suspend fun resetPassword(email: String, code: String, newPassword: String) = answer("reset $email $code", reset)

    companion object {
        val USER = AccountUser("u1", AccountKind.EMAIL, "rahim@example.com", "Rahim")
    }
}

class AuthFlowTest {
    private val backend = FakeAuthBackend()
    private var now = 1_000_000L
    private val flow = AuthFlow(backend) { now }
    private val state get() = flow.state.value

    private fun failure(code: String, status: Int = 400) = ApiResult.Failure(status, code, "server text")

    private fun AuthError?.code(): String? = ((this?.message as? AuthMessage.Api)?.result as? ApiResult.Failure)?.code

    private fun AuthError?.problem(): InputProblem? = (this?.message as? AuthMessage.Invalid)?.problem

    private suspend fun toPassword() {
        flow.submitIdentifier("rahim@example.com")
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        backend.calls.clear()
    }

    // Start

    @Test
    fun startsOnStepOneWithTheEmailAndReason() {
        flow.start(" rahim@example.com ", AuthFlow.REASON_SESSION_EXPIRED)
        assertEquals(AuthScreen.Identify("rahim@example.com"), state.screen)
        assertEquals(AuthNotice.SESSION_EXPIRED, state.notice)
        flow.start(null, null)
        assertEquals("only the first start counts (rotation)", AuthNotice.SESSION_EXPIRED, state.notice)
    }

    @Test
    fun startReasons() {
        val deleted = AuthFlow(backend) { now }
        deleted.start(null, AuthFlow.REASON_ACCOUNT_DELETED)
        assertEquals(AuthNotice.ACCOUNT_DELETED, deleted.state.value.notice)
        val signedOut = AuthFlow(backend) { now }
        signedOut.start(null, "signed_out")
        assertNull(signedOut.state.value.notice)
        assertEquals(AuthScreen.Identify(""), signedOut.state.value.screen)
    }

    // Step 1: validation before any request

    @Test
    fun invalidInputMakesNoRequest() = runBlocking {
        flow.submitIdentifier("")
        assertEquals(InputProblem.IDENTIFIER_EMPTY, state.errorFor(AuthField.IDENTIFIER).problem())
        flow.submitIdentifier("rahim@")
        assertEquals(InputProblem.EMAIL_INVALID, state.errorFor(AuthField.IDENTIFIER).problem())
        flow.submitIdentifier("rahim")
        assertEquals(InputProblem.IDENTIFIER_INVALID, state.errorFor(AuthField.IDENTIFIER).problem())
        flow.submitIdentifier("4000 0000 0002")
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, state.errorFor(AuthField.IDENTIFIER).code())
        assertTrue(backend.calls.isEmpty())
        assertTrue(state.screen is AuthScreen.Identify)
    }

    // Step 1: routing

    @Test
    fun existingVerifiedEmailGoesToPassword() = runBlocking {
        flow.submitIdentifier(" Rahim@Example.com")
        assertEquals(listOf("identify rahim@example.com"), backend.calls)
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertFalse(state.busy)
    }

    @Test
    fun unknownEmailGoesToRegister() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = false, emailVerified = false))
        flow.submitIdentifier("new@example.com")
        assertEquals(AuthScreen.Register("new@example.com"), state.screen)
    }

    @Test
    fun unverifiedEmailSendsACodeAndGoesToOtp() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = false))
        flow.submitIdentifier("unverified@example.com")
        assertEquals(listOf("identify unverified@example.com", "resend unverified@example.com VERIFY_EMAIL"), backend.calls)
        assertEquals(AuthScreen.VerifyEmail("unverified@example.com"), state.screen)
        assertEquals(60, flow.resendSecondsLeft())
    }

    @Test
    fun codeScreenOpensEvenIfSendingTheCodeFailed() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = false))
        backend.resend = failure(ErrorCodes.RATE_LIMITED, 429)
        flow.submitIdentifier("unverified@example.com")
        assertEquals(AuthScreen.VerifyEmail("unverified@example.com"), state.screen)
        assertEquals(ErrorCodes.RATE_LIMITED, state.generalError.code())
        assertEquals("resend is available at once", 0, flow.resendSecondsLeft())
    }

    @Test
    fun identifyErrorsShowUnderTheField() = runBlocking {
        backend.identify = ApiResult.NetworkError(IOException("offline"))
        flow.submitIdentifier("rahim@example.com")
        val error = state.errorFor(AuthField.IDENTIFIER)
        assertTrue((error?.message as AuthMessage.Api).result is ApiResult.NetworkError)
        assertTrue(state.screen is AuthScreen.Identify)
        assertFalse(state.busy)
        // Retry: pressing Log in again sends the request again.
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = true))
        flow.submitIdentifier("rahim@example.com")
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertTrue(state.errors.isEmpty())
    }

    @Test
    fun validCardSignsInDirectly() = runBlocking {
        flow.submitIdentifier("4000 0000 0003")
        assertEquals(listOf("card"), backend.calls)
        assertTrue(state.signedIn)
    }

    @Test
    fun refusedCardShowsUnderTheField() = runBlocking {
        for (code in listOf(ErrorCodes.INVALID_CARD, ErrorCodes.CARD_IN_USE, ErrorCodes.RATE_LIMITED)) {
            backend.card = failure(code, 401)
            flow.submitIdentifier("0000 0000 0000")
            assertEquals(code, state.errorFor(AuthField.IDENTIFIER).code())
            assertFalse(state.signedIn)
        }
    }

    @Test
    fun busyWhileARequestRunsAndASecondSubmitIsIgnored() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        backend.gate = gate
        val job = launch(Dispatchers.Unconfined) { flow.submitIdentifier("rahim@example.com") }
        assertTrue(state.busy)
        flow.submitIdentifier("other@example.com")
        assertEquals(listOf("identify rahim@example.com"), backend.calls)
        gate.complete(Unit)
        job.join()
        assertFalse(state.busy)
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
    }

    @Test
    fun answerForAScreenTheUserLeftIsDropped() = runBlocking {
        toPassword()
        val gate = CompletableDeferred<Unit>()
        backend.gate = gate
        backend.signIn = failure(ErrorCodes.INVALID_CREDENTIALS, 401)
        val job = launch(Dispatchers.Unconfined) { flow.submitPassword("wrong") }
        assertTrue(flow.back())
        assertFalse("the step the user went back to is not busy", state.busy)
        gate.complete(Unit)
        job.join()
        yield()
        assertTrue(state.screen is AuthScreen.Identify)
        assertTrue(state.errors.isEmpty())
    }

    @Test
    fun signInThatFinishesAfterLeavingTheScreenStillCounts() = runBlocking {
        toPassword()
        val gate = CompletableDeferred<Unit>()
        backend.gate = gate
        val job = launch(Dispatchers.Unconfined) { flow.submitPassword("password123") }
        flow.back()
        gate.complete(Unit)
        job.join()
        assertTrue("the session exists, so the VPN screen opens", state.signedIn)
    }

    // Step 2

    @Test
    fun passwordSignsIn() = runBlocking {
        toPassword()
        flow.submitPassword("password123")
        assertEquals(listOf("signIn rahim@example.com"), backend.calls)
        assertTrue(state.signedIn)
    }

    @Test
    fun emptyPasswordMakesNoRequest() = runBlocking {
        toPassword()
        flow.submitPassword("")
        assertEquals(InputProblem.PASSWORD_EMPTY, state.errorFor(AuthField.PASSWORD).problem())
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun wrongPasswordShowsOnThePasswordField() = runBlocking {
        toPassword()
        backend.signIn = failure(ErrorCodes.INVALID_CREDENTIALS, 401)
        flow.submitPassword("nope")
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, state.errorFor(AuthField.PASSWORD).code())
        assertNull(state.generalError)
        flow.clearError(AuthField.PASSWORD)
        assertTrue(state.errors.isEmpty())
    }

    @Test
    fun otherSignInErrorsAreGeneral() = runBlocking {
        toPassword()
        backend.signIn = failure(ErrorCodes.RATE_LIMITED, 429)
        flow.submitPassword("password123")
        assertEquals(ErrorCodes.RATE_LIMITED, state.generalError.code())
        flow.clearError(AuthField.PASSWORD)
        assertEquals("typing keeps the general error", ErrorCodes.RATE_LIMITED, state.generalError.code())
    }

    @Test
    fun twoFactorAccountStaysOnThePasswordStep() = runBlocking {
        toPassword()
        backend.signIn = failure(ErrorCodes.TWO_FACTOR_ACCOUNT, 0)
        flow.submitPassword("password123")
        assertEquals(ErrorCodes.TWO_FACTOR_ACCOUNT, state.generalError.code())
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertFalse(state.signedIn)
    }

    // Registration and code

    @Test
    fun registrationIsValidatedFieldByField() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = false, emailVerified = false))
        flow.submitIdentifier("new@example.com")
        backend.calls.clear()
        flow.submitRegistration(" ", "new@", "short", "other")
        assertEquals(InputProblem.NAME_EMPTY, state.errorFor(AuthField.NAME).problem())
        assertEquals(InputProblem.EMAIL_INVALID, state.errorFor(AuthField.EMAIL).problem())
        assertEquals(InputProblem.PASSWORD_SHORT, state.errorFor(AuthField.PASSWORD).problem())
        assertEquals(InputProblem.PASSWORD_MISMATCH, state.errorFor(AuthField.CONFIRM).problem())
        assertTrue(backend.calls.isEmpty())
        flow.clearError(AuthField.NAME)
        assertNull(state.errorFor(AuthField.NAME))
        assertEquals(3, state.errors.size)
    }

    @Test
    fun registrationThenCodeSignsIn() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = false, emailVerified = false))
        flow.submitIdentifier("new@example.com")
        flow.submitRegistration(" Rahim ", " New@Example.com ", "password1234", "password1234")
        assertEquals("register new@example.com Rahim", backend.calls.last())
        assertEquals("the server already sent a code", AuthScreen.VerifyEmail("new@example.com"), state.screen)
        assertTrue(backend.calls.none { it.startsWith("resend") })
        assertEquals(60, flow.resendSecondsLeft())

        flow.submitCode("12345")
        assertEquals(InputProblem.CODE_INVALID, state.errorFor(AuthField.CODE).problem())
        backend.verify = failure(ErrorCodes.INVALID_LOGIN_CODE, 401)
        flow.submitCode("111111")
        assertEquals(ErrorCodes.INVALID_LOGIN_CODE, state.errorFor(AuthField.CODE).code())
        backend.verify = ApiResult.Success(FakeAuthBackend.USER)
        flow.submitCode("123 456")
        assertEquals("verify new@example.com 123456", backend.calls.last())
        assertTrue(state.signedIn)
    }

    @Test
    fun confirmedWithoutASessionAsksForThePassword() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = false))
        flow.submitIdentifier("rahim@example.com")
        backend.verify = ApiResult.Success(null)
        flow.submitCode("123456")
        assertFalse(state.signedIn)
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertEquals(AuthNotice.EMAIL_CONFIRMED, state.notice)
        assertTrue("back returns to step 1", flow.back())
        assertEquals(AuthScreen.Identify("rahim@example.com"), state.screen)
    }

    @Test
    fun refusedRegistrationStaysOnTheForm() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = false, emailVerified = false))
        flow.submitIdentifier("new@example.com")
        backend.register = failure(ErrorCodes.RATE_LIMITED, 429)
        flow.submitRegistration("Rahim", "new@example.com", "password1234", "password1234")
        assertEquals(ErrorCodes.RATE_LIMITED, state.generalError.code())
        assertTrue(state.screen is AuthScreen.Register)
    }

    @Test
    fun signUpOpensAnEmptyForm() = runBlocking {
        flow.openRegister()
        assertEquals(AuthScreen.Register(""), state.screen)
        assertTrue(backend.calls.isEmpty())
        flow.openRegister()
        assertTrue("back returns to step 1", flow.back())
        assertTrue(state.screen is AuthScreen.Identify)
        assertFalse("a second tap adds no second form", flow.back())
    }

    @Test
    fun signUpWithANewEmailRegisters() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = false, emailVerified = false))
        flow.openRegister()
        flow.submitRegistration("Rahim", "New@example.com", "password1234", "password1234")
        assertEquals(listOf("identify new@example.com", "register new@example.com Rahim"), backend.calls)
        assertEquals(AuthScreen.VerifyEmail("new@example.com"), state.screen)
    }

    @Test
    fun signUpWithAnExistingEmailAsksForItsPassword() = runBlocking {
        flow.openRegister()
        flow.submitRegistration("Rahim", "rahim@example.com", "password1234", "password1234")
        assertEquals("no code would come", listOf("identify rahim@example.com"), backend.calls)
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertEquals(AuthNotice.EMAIL_HAS_ACCOUNT, state.notice)
        assertTrue(flow.back())
        assertEquals(AuthScreen.Identify("rahim@example.com"), state.screen)
    }

    @Test
    fun signUpWithAnUnconfirmedEmailSendsACode() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = false))
        flow.openRegister()
        flow.submitRegistration(" Rahim ", "unverified@example.com", "password1234", "password1234")
        assertEquals(
            listOf("identify unverified@example.com", "remember unverified@example.com Rahim", "resend unverified@example.com VERIFY_EMAIL"),
            backend.calls,
        )
        assertEquals(AuthScreen.VerifyEmail("unverified@example.com"), state.screen)
        assertEquals(60, flow.resendSecondsLeft())
    }

    @Test
    fun signUpThatCannotCheckTheEmailStaysOnTheForm() = runBlocking {
        backend.identify = ApiResult.NetworkError(IOException("offline"))
        flow.openRegister()
        flow.submitRegistration("Rahim", "new@example.com", "password1234", "password1234")
        assertEquals(listOf("identify new@example.com"), backend.calls)
        assertTrue((state.generalError?.message as AuthMessage.Api).result is ApiResult.NetworkError)
        assertTrue(state.screen is AuthScreen.Register)
        assertFalse(state.busy)
    }

    @Test
    fun emailChangedOnTheFormIsCheckedToo() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = false, emailVerified = false))
        flow.submitIdentifier("new@example.com")
        backend.calls.clear()
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = true))
        flow.submitRegistration("Rahim", "rahim@example.com", "password1234", "password1234")
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
    }

    @Test
    fun resendWaitsSixtySeconds() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = false))
        flow.submitIdentifier("unverified@example.com")
        backend.calls.clear()
        now += 18_500
        assertEquals(42, flow.resendSecondsLeft())
        flow.resendCode()
        assertTrue("too early: no request", backend.calls.isEmpty())
        now += 41_500
        assertEquals(0, flow.resendSecondsLeft())
        flow.resendCode()
        assertEquals(listOf("resend unverified@example.com VERIFY_EMAIL"), backend.calls)
        assertEquals(AuthNotice.CODE_SENT, state.notice)
        assertEquals(60, flow.resendSecondsLeft())
    }

    @Test
    fun changeEmailGoesBackToStepOneWithTheEmail() = runBlocking {
        backend.identify = ApiResult.Success(IdentifyResponse(exists = true, emailVerified = false))
        flow.submitIdentifier("unverified@example.com")
        flow.changeEmail()
        assertEquals(AuthScreen.Identify("unverified@example.com"), state.screen)
        assertFalse("step 1 is the first screen again", flow.back())
    }

    // Password reset

    @Test
    fun forgotThenResetReturnsToPassword() = runBlocking {
        toPassword()
        flow.openForgot()
        assertEquals(AuthScreen.Forgot("rahim@example.com"), state.screen)
        flow.submitForgot("bad")
        assertEquals(InputProblem.EMAIL_INVALID, state.errorFor(AuthField.EMAIL).problem())
        flow.submitForgot("Rahim@example.com")
        assertEquals(AuthScreen.Reset("rahim@example.com"), state.screen)
        assertEquals(60, flow.resendSecondsLeft())

        backend.calls.clear()
        flow.submitReset("12", "short", "different")
        assertEquals(3, state.errors.size)
        assertTrue(backend.calls.isEmpty())

        backend.reset = failure(ErrorCodes.INVALID_LOGIN_CODE, 401)
        flow.submitReset("123456", "newpassword1", "newpassword1")
        assertEquals(ErrorCodes.INVALID_LOGIN_CODE, state.errorFor(AuthField.CODE).code())

        now += 60_000
        flow.resendCode()
        assertEquals("resend rahim@example.com RESET_PASSWORD", backend.calls.last())

        backend.reset = ApiResult.Success(Unit)
        flow.submitReset("123456", "newpassword1", "newpassword1")
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertEquals(AuthNotice.PASSWORD_CHANGED, state.notice)
        assertFalse(state.signedIn)
        assertTrue(flow.back())
        assertTrue(state.screen is AuthScreen.Identify)
    }

    @Test
    fun resetForAnotherEmailOpensThatEmailsPasswordStep() = runBlocking {
        toPassword()
        flow.openForgot()
        flow.submitForgot("karim@example.com")
        flow.submitReset("123456", "newpassword1", "newpassword1")
        assertEquals(AuthScreen.Password("karim@example.com"), state.screen)
        flow.back()
        assertEquals(AuthScreen.Identify(), state.screen)
    }

    @Test
    fun backWalksTheSteps() = runBlocking {
        assertFalse(flow.back())
        toPassword()
        flow.openForgot()
        assertTrue(flow.back())
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertTrue(flow.back())
        assertFalse(flow.back())
    }

    @Test
    fun actionsForAnotherScreenAreIgnored() = runBlocking {
        flow.submitPassword("password123")
        flow.submitCode("123456")
        flow.submitForgot("rahim@example.com")
        flow.submitReset("123456", "password1234", "password1234")
        flow.submitRegistration("Rahim", "rahim@example.com", "password1234", "password1234")
        flow.resendCode()
        flow.openForgot()
        assertTrue(backend.calls.isEmpty())
        assertEquals(AuthScreen.Identify(), state.screen)
    }
}

class AuthFlowCrashTest {
    @Test
    fun anExceptionFromTheBackendBecomesAnError() = runBlocking {
        val backend = object : AuthBackend by FakeAuthBackend() {
            override suspend fun identify(email: String): ApiResult<IdentifyResponse> = throw IllegalStateException("store")
        }
        val flow = AuthFlow(backend) { 0L }
        flow.submitIdentifier("rahim@example.com")
        val error = flow.state.value.errorFor(AuthField.IDENTIFIER)
        assertTrue((error?.message as AuthMessage.Api).result is ApiResult.UnexpectedResponse)
        assertFalse(flow.state.value.busy)
    }
}
