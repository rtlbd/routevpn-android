/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The debug mock must follow the same contract as the real API, through the real client stack. */
class MockBackendInterceptorTest {
    private fun account(store: MemoryTokenStore = MemoryTokenStore()) =
        TestAccount("https://mock.routevpn.invalid/", store, MockBackendInterceptor(latencyMillis = 0))

    @Test
    fun identify() = runBlocking {
        val repository = account().repository
        assertEquals(true, (repository.identify("rahim@example.com") as ApiResult.Success).value.exists)
        assertEquals(false, (repository.identify("new@example.com") as ApiResult.Success).value.exists)
        assertEquals(ErrorCodes.VALIDATION_ERROR, (repository.identify("not-an-email") as ApiResult.Failure).code)
    }

    @Test
    fun emailSignInAndSubscription() = runBlocking {
        val repository = account().repository
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, (repository.signIn("rahim@example.com", "wrong") as ApiResult.Failure).code)
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        assertTrue((repository.subscription() as ApiResult.Success).value.active)
    }

    @Test
    fun cards() = runBlocking {
        val repository = account().repository
        val user = (repository.signInWithCard("4000 0000 0000 0002") as ApiResult.Success).value
        assertEquals(AccountKind.CARD, user.kind)
        assertEquals("0002", user.cardLast4)
        // 0000 4821 7730 1959 and 9000 0000 0000 0001 have valid check digits.
        assertEquals(ErrorCodes.INVALID_CARD, (repository.signInWithCard("0000 4821 7730 1959") as ApiResult.Failure).code)
        assertEquals(ErrorCodes.CARD_EXPIRED, (repository.signInWithCard("9000 0000 0000 0001") as ApiResult.Failure).code)
    }

    @Test
    fun sessionSurvivesARestart() = runBlocking {
        val store = MemoryTokenStore()
        account(store).repository.signIn("rahim@example.com", "password123")
        val restarted = account(store).repository
        restarted.restore()
        assertTrue(restarted.state.value is SessionState.SignedIn)
        assertTrue(restarted.subscription() is ApiResult.Success)
        restarted.signOut()
        assertEquals(SessionState.SignedOut, restarted.state.value)
    }
}
