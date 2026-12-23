/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.auth

import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.TestAccount
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The login flow against the debug mock, through the real repository and HTTP client. */
class AuthFlowMockBackendTest {
    private val account = TestAccount("https://mock.routevpn.invalid/", testInterceptor = MockBackendInterceptor(latencyMillis = 0))
    private val flow = AuthFlow(RepositoryAuthBackend(account.repository)) { 0L }
    private val state get() = flow.state.value

    private fun signedInKind(): AccountKind? = (account.repository.state.value as? SessionState.SignedIn)?.user?.kind

    private fun AuthError?.code(): String? = ((this?.message as? AuthMessage.Api)?.result as? ApiResult.Failure)?.code

    @Test
    fun emailAndPassword() = runBlocking {
        flow.submitIdentifier("rahim@example.com")
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        flow.submitPassword("wrong-password")
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, state.errorFor(AuthField.PASSWORD).code())
        flow.submitPassword(MockBackendInterceptor.TEST_PASSWORD)
        assertTrue(state.signedIn)
        assertEquals(AccountKind.EMAIL, signedInKind())
    }

    @Test
    fun cardNumber() = runBlocking {
        flow.submitIdentifier("0000 0000 0000")
        assertEquals(ErrorCodes.INVALID_CARD, state.errorFor(AuthField.IDENTIFIER).code())
        flow.submitIdentifier("4000 0000 0003")
        assertTrue(state.signedIn)
        assertEquals(AccountKind.CARD, signedInKind())
    }

    @Test
    fun unverifiedEmailVerifiesWithTheCode() = runBlocking {
        flow.submitIdentifier("unverified@example.com")
        assertEquals(AuthScreen.VerifyEmail("unverified@example.com"), state.screen)
        flow.submitCode("000000")
        assertEquals(ErrorCodes.INVALID_LOGIN_CODE, state.errorFor(AuthField.CODE).code())
        flow.submitCode(MockBackendInterceptor.OTP)
        assertTrue(state.signedIn)
    }

    @Test
    fun newEmailRegistersVerifiesAndSignsIn() = runBlocking {
        flow.submitIdentifier("someone.new@example.com")
        assertEquals(AuthScreen.Register("someone.new@example.com"), state.screen)
        flow.submitRegistration("Someone", "someone.new@example.com", "password1234", "password1234")
        assertEquals(AuthScreen.VerifyEmail("someone.new@example.com"), state.screen)
        flow.submitCode(MockBackendInterceptor.OTP)
        assertTrue(state.signedIn)
    }

    @Test
    fun signUpButtonRegistersVerifiesAndSignsIn() = runBlocking {
        flow.openRegister()
        flow.submitRegistration("Someone", "someone.new@example.com", "password1234", "password1234")
        assertEquals(AuthScreen.VerifyEmail("someone.new@example.com"), state.screen)
        flow.submitCode(MockBackendInterceptor.OTP)
        assertTrue(state.signedIn)
    }

    @Test
    fun signUpWithAnUnconfirmedEmailKeepsTheTypedPassword() = runBlocking {
        flow.openRegister()
        flow.submitRegistration("Someone", "unverified@example.com", "password1234", "password1234")
        assertEquals(AuthScreen.VerifyEmail("unverified@example.com"), state.screen)
        flow.submitCode(MockBackendInterceptor.OTP)
        assertTrue(state.signedIn)
        assertEquals("Someone", (account.repository.state.value as SessionState.SignedIn).user.name)
        assertTrue(account.repository.signIn("unverified@example.com", "password1234") is ApiResult.Success)
    }

    @Test
    fun twoFactorAccountIsRefused() = runBlocking {
        flow.submitIdentifier("staff@example.com")
        flow.submitPassword(MockBackendInterceptor.TEST_PASSWORD)
        assertEquals(ErrorCodes.TWO_FACTOR_ACCOUNT, state.generalError.code())
        assertEquals(null, signedInKind())
    }

    @Test
    fun passwordReset() = runBlocking {
        flow.submitIdentifier("rahim@example.com")
        flow.openForgot()
        flow.submitForgot("rahim@example.com")
        assertEquals(AuthScreen.Reset("rahim@example.com"), state.screen)
        flow.submitReset(MockBackendInterceptor.OTP, "newpassword1", "newpassword1")
        assertEquals(AuthScreen.Password("rahim@example.com"), state.screen)
        assertEquals(AuthNotice.PASSWORD_CHANGED, state.notice)
        flow.submitPassword("newpassword1")
        assertTrue(state.signedIn)
    }
}
