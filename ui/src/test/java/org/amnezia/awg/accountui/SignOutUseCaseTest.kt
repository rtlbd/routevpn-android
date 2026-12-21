/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.accountui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.amnezia.awg.account.MemoryTokenStore
import org.amnezia.awg.account.TestAccount
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.mock.MockBackendInterceptor
import org.amnezia.awg.account.session.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SignOutUseCaseTest {
    /** Records the order of the steps; [failing] steps throw, [tunnelDown] gates the tunnel step. */
    private class FakeSteps(
        private val failing: Set<String> = emptySet(),
        private val tunnelDown: CompletableDeferred<Unit>? = null,
        private val onEndSession: suspend () -> Unit = {},
    ) : SignOutSteps {
        val calls = mutableListOf<String>()
        var tunnelUp = true

        private fun record(name: String) {
            calls += name
            if (name in failing) throw IOException("$name failed")
        }

        override suspend fun stopTunnel(): Boolean {
            tunnelDown?.await()
            record(STOP)
            tunnelUp = false
            return true
        }

        override suspend fun endSession() {
            // The server logout must never happen while the tunnel is still up.
            assertFalse("tunnel still up at logout", tunnelUp && STOP !in failing)
            record(END)
            onEndSession()
        }

        override suspend fun deleteTunnel() = record(DELETE)

        override suspend fun forgetTunnelState() = record(FORGET)

        override suspend fun clearDeviceKey() = record(KEY)

        override suspend fun clearSelectedLocation() = record(LOCATION)

        override suspend fun clearNetworkProfile() = record(PROFILE)
    }

    @Test
    fun theSigningOutSignalWrapsEveryStep() = runBlocking {
        val calls = mutableListOf<String>()
        val steps = object : SignOutSteps by FakeSteps(failing = setOf(STOP)) {
            override fun beginSignOut() {
                calls += "begin"
            }

            override fun endSignOut() {
                calls += "end"
            }

            override suspend fun stopTunnel(): Boolean {
                calls += STOP
                throw IOException("down failed")
            }

            override suspend fun clearNetworkProfile() {
                calls += PROFILE
            }
        }
        SignOutUseCase(steps).signOut()
        assertEquals(listOf("begin", STOP, PROFILE, "end"), calls)
        calls.clear()
        SignOutUseCase(steps).afterAccountDeleted()
        assertEquals(listOf("begin", STOP, PROFILE, "end"), calls)
    }

    @Test
    fun signOutBringsTheTunnelDownBeforeLogoutAndCleanup() = runBlocking {
        val steps = FakeSteps()
        SignOutUseCase(steps).signOut()
        assertEquals(listOf(STOP, END, DELETE, FORGET, KEY, LOCATION, PROFILE), steps.calls)
    }

    @Test
    fun signOutWaitsForTheTunnelToBeDown() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val steps = FakeSteps(tunnelDown = gate)
        val job = async { SignOutUseCase(steps).signOut() }
        repeat(5) { yield() }
        assertTrue("nothing may run before the tunnel is down", steps.calls.isEmpty())
        gate.complete(Unit)
        job.await()
        assertEquals(STOP, steps.calls.first())
        assertEquals(7, steps.calls.size)
    }

    @Test
    fun everyStepRunsEvenIfOneFails() = runBlocking {
        val logged = mutableListOf<String>()
        val steps = FakeSteps(failing = setOf(STOP, END, DELETE))
        SignOutUseCase(steps) { message, _ -> logged += message }.signOut()
        assertEquals(listOf(STOP, END, DELETE, FORGET, KEY, LOCATION, PROFILE), steps.calls)
        assertEquals(3, logged.size)
    }

    @Test
    fun cleanupFinishesWhenTheCallerIsCancelled() = runBlocking {
        val steps = FakeSteps(onEndSession = { delay(50) })
        val job = async { SignOutUseCase(steps).signOut() }
        while (END !in steps.calls) yield()
        job.cancel()
        try {
            job.await()
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertEquals(listOf(STOP, END, DELETE, FORGET, KEY, LOCATION, PROFILE), steps.calls)
    }

    @Test
    fun afterAccountDeletedSkipsTheServerLogout() = runBlocking {
        val steps = FakeSteps()
        SignOutUseCase(steps).afterAccountDeleted()
        assertEquals(listOf(STOP, DELETE, FORGET, KEY, LOCATION, PROFILE), steps.calls)
    }

    @Test
    fun deleteAccountCleansUpOnlyAfterTheServerConfirmed() = runBlocking {
        val steps = FakeSteps()
        val confirmations = mutableListOf<String>()
        val refused = DeleteAccountUseCase({ confirmations += it; ApiResult.Failure(401, ErrorCodes.INVALID_CREDENTIALS, null) }, SignOutUseCase(steps))
        assertEquals(ErrorCodes.INVALID_CREDENTIALS, (refused("wrong") as ApiResult.Failure).code)
        assertTrue("nothing cleared after a refusal", steps.calls.isEmpty())

        val offline = DeleteAccountUseCase({ ApiResult.NetworkError(IOException("offline")) }, SignOutUseCase(steps))
        assertTrue(offline("secret") is ApiResult.NetworkError)
        assertTrue(steps.calls.isEmpty())

        val accepted = DeleteAccountUseCase({ confirmations += it; ApiResult.Success(Unit) }, SignOutUseCase(steps))
        assertTrue(accepted("right") is ApiResult.Success)
        assertEquals(listOf(STOP, DELETE, FORGET, KEY, LOCATION, PROFILE), steps.calls)
        assertEquals(listOf("wrong", "right"), confirmations)
    }

    @Test
    fun deleteAccountNeedsAConfirmation() = runBlocking {
        var called = false
        val useCase = DeleteAccountUseCase({ called = true; ApiResult.Success(Unit) }, SignOutUseCase(FakeSteps()))
        assertEquals(ErrorCodes.VALIDATION_FAILED, (useCase("  ") as ApiResult.Failure).code)
        assertFalse(called)
    }

    @Test
    fun withTheMockBackend() = runBlocking {
        val store = MemoryTokenStore()
        val account = TestAccount("https://mock.routevpn.invalid/", store, MockBackendInterceptor(latencyMillis = 0))
        val repository = account.repository
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        val steps = FakeSteps(onEndSession = { repository.signOut() })
        SignOutUseCase(steps).signOut()
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertNull(store.stored)
        assertEquals(listOf(STOP, END, DELETE, FORGET, KEY, LOCATION, PROFILE), steps.calls)

        // Delete account: card accounts confirm with their card number.
        assertTrue(repository.signInWithCard("4000 0000 0003") is ApiResult.Success)
        val deleteSteps = FakeSteps()
        val delete = DeleteAccountUseCase(repository::deleteAccount, SignOutUseCase(deleteSteps))
        assertEquals(ErrorCodes.INVALID_CARD_FORMAT, (delete("1234") as ApiResult.Failure).code)
        assertTrue(deleteSteps.calls.isEmpty())
        assertTrue(delete("4000-0000-0003") is ApiResult.Success)
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertEquals(listOf(STOP, DELETE, FORGET, KEY, LOCATION, PROFILE), deleteSteps.calls)
    }

    private companion object {
        const val STOP = "stopTunnel"
        const val END = "endSession"
        const val DELETE = "deleteTunnel"
        const val FORGET = "forgetTunnelState"
        const val KEY = "clearDeviceKey"
        const val LOCATION = "clearSelectedLocation"
        const val PROFILE = "clearNetworkProfile"
    }
}
