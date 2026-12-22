/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.LocationDto
import org.amnezia.awg.account.api.ServerDto
import org.amnezia.awg.account.api.SubscriptionDto
import org.amnezia.awg.account.store.AccountSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What [AccountRepository] keeps in its account snapshot, for whom, and when it forgets it. */
class AccountSnapshotTest {
    private val server = MockWebServer()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.shutdown()

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val serversJson = data("""[{"region_code":"sg","country_code":"SG","cities":["Singapore"],"load":"low","allowed":true}]""")

    private suspend fun signedIn(snapshot: MemorySnapshotCache = MemorySnapshotCache()): TestAccount {
        val account = TestAccount(server.url("/").toString(), snapshot = snapshot)
        server.enqueue(json(200, loginJson("a1", "r1")))
        server.enqueue(json(200, profileJson()))
        assertTrue(account.repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        server.takeRequest()
        server.takeRequest()
        return account
    }

    @Test
    fun answersAreStoredForTheSignedInAccount() = runBlocking {
        val account = signedIn()
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        server.enqueue(json(200, serversJson))
        val plan = (account.repository.subscription() as ApiResult.Success).value
        account.repository.locations()

        assertEquals(plan, account.repository.cachedSubscription())
        assertEquals(listOf(LocationDto("sg", "SG", listOf("Singapore"), load = "low")), account.repository.cachedLocations())
        assertEquals("u1", account.snapshot.stored?.accountId)
        assertEquals(1_800_000_000_000L, account.snapshot.stored?.subscriptionAtMillis)
    }

    @Test
    fun aFailedAnswerKeepsTheStoredCopy() = runBlocking {
        val stored = SubscriptionDto(true, "Monthly", "2027-01-11T00:00:00Z", 3, 1)
        val account = signedIn()
        account.snapshot.stored = AccountSnapshot("u1", subscription = stored)
        server.enqueue(json(503, """{"error":{"code":"unavailable","message":"x","request_id":"r","details":null}}"""))
        assertTrue(account.repository.subscription() !is ApiResult.Success)
        assertEquals(stored, account.repository.cachedSubscription())
    }

    @Test
    fun anotherAccountsCopyIsNeverRead() = runBlocking {
        val account = signedIn()
        account.snapshot.stored = AccountSnapshot("someone-else", subscription = SubscriptionDto(true, "Yearly"))
        assertNull(account.repository.cachedSubscription())
        assertNull(account.repository.cachedLocations())
        assertNull(account.repository.lastServer())
    }

    @Test
    fun signingInForgetsTheCopyOfTheSessionBefore() = runBlocking {
        val snapshot = MemorySnapshotCache(AccountSnapshot("u1", subscription = SubscriptionDto(true, "Monthly")))
        signedIn(snapshot)
        assertNull(snapshot.stored)
    }

    @Test
    fun signingOutForgetsTheCopy() = runBlocking {
        val account = signedIn()
        account.repository.rememberServer(ServerDto("sg", "SG", "Singapore"))
        assertEquals("sg", account.repository.lastServer()?.regionCode)
        server.enqueue(MockResponse().setResponseCode(204)) // logout
        account.repository.signOut()
        assertNull(account.snapshot.stored)
        assertNull(account.repository.lastServer())
    }

    @Test
    fun signedOutNothingIsReadOrWritten() = runBlocking {
        val account = TestAccount(server.url("/").toString())
        account.repository.restore()
        account.repository.rememberServer(ServerDto("sg", "SG"))
        assertNull(account.snapshot.stored)
        assertNull(account.repository.cachedSubscription())
    }

    @Test
    fun aBrokenStoreNeverFailsTheApiCall() = runBlocking {
        val account = signedIn()
        account.snapshot.failing = true
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue(account.repository.subscription() is ApiResult.Success)
        assertNull(account.repository.cachedSubscription())
        account.repository.rememberServer(ServerDto("sg", "SG"))
    }
}
