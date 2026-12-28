/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.api.ApiResult
import org.amnezia.awg.account.api.ErrorCodes
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.SessionState
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.store.DataStoreTokenStore
import org.amnezia.awg.account.store.DeviceKeyStore
import org.amnezia.awg.account.store.KeystoreSecretBox
import org.amnezia.awg.account.store.SealingKeys
import org.amnezia.awg.account.store.SecretBox
import org.amnezia.awg.account.store.SecretGoneException
import org.amnezia.awg.account.store.SecretKeyMissingException
import org.amnezia.awg.account.store.SecretUnavailableException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.IllegalBlockSizeException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * What a Keystore error means for the stored session and the device key: gone for good (deleted,
 * as before) or not now (kept, tried again), with the app's real stores, session and box.
 */
class KeystoreTroubleTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val dataStore by lazy {
        PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("account.preferences_pb") }
    }
    private val server = MockWebServer()
    private val box = TroubledBox()
    private val waits = mutableListOf<Long>()
    private val session = StoredSession("r1", AccountUser("u1", AccountKind.EMAIL, "rahim@example.com"))

    @After
    fun stop() {
        scope.cancel()
        server.shutdown()
    }

    private fun tokens(store: DataStore<Preferences> = dataStore) =
        DataStoreTokenStore(store, box, ApiClientFactory.json, sleep = { waits += it })

    private fun keys(store: DataStore<Preferences> = dataStore) = DeviceKeyStore(store, box, sleep = { waits += it })

    private suspend fun raw(name: String) = dataStore.data.first()[stringPreferencesKey(name)]

    /** The Keystore's own error object below an [UnrecoverableKeyException] means "some other error" (AndroidKeyStoreProvider). */
    private val notNow = listOf(
        ProviderException("Keystore busy"),
        KeyStoreException("no answer"),
        InvalidKeyException("Keystore operation failed", KeyStoreException("too many operations")),
        IllegalBlockSizeException("doFinal").apply { initCause(KeyStoreException("system error")) },
        UnrecoverableKeyException("Failed to obtain information about key").apply { initCause(KeyStoreException("system error")) },
        IllegalStateException("service died"),
        IOException("read error"),
    )

    private val forGood = listOf(
        AEADBadTagException(),
        UnrecoverableKeyException("User changed or deleted their auth credentials"),
        IllegalArgumentException("other scheme"),
        SecretGoneException("invalidated"),
        SecretKeyMissingException(),
    )

    // The stores

    @Test
    fun oneErrorIsReadPast() = runBlocking {
        tokens().save(session)
        val pair = keys().getOrCreate()
        for (error in notNow) {
            box.error = error
            waits.clear()
            box.failures = 2
            assertEquals(error.toString(), session, tokens().load())
            box.failures = 2
            assertEquals(error.toString(), pair.privateKey, keys().current()?.privateKey)
            assertEquals(4, waits.size)
            assertTrue("within about a second", waits.take(2).sum() in 100..1_000)
        }
    }

    @Test
    fun aLastingErrorDeletesNothing() = runBlocking {
        tokens().save(session)
        val pair = keys().getOrCreate()
        for (error in notNow) {
            box.error = error
            box.failures = Int.MAX_VALUE
            assertUnavailable { tokens().load() }
            assertUnavailable { keys().current() }
            assertUnavailable { keys().getOrCreate() }
            box.failures = 0
            assertEquals(session, tokens().load())
            assertEquals(pair.privateKey, keys().getOrCreate().privateKey)
        }
    }

    @Test
    fun whatIsGoneForGoodIsForgotten() = runBlocking {
        for (error in forGood) {
            box.failures = 0
            tokens().save(session)
            val pair = keys().replace()
            box.error = error
            box.failures = Int.MAX_VALUE
            assertNull(error.toString(), tokens().load())
            assertNull("deleted", raw("session"))
            assertNull(keys().current())
            box.failures = if (error is SecretKeyMissingException) 3 else 1
            assertNotEquals(pair.privateKey, keys().getOrCreate().privateKey)
        }
    }

    @Test
    fun damagedValuesAreGoneForGood() = runBlocking {
        val sealedText = box.seal("not json".encodeToByteArray()).toByteString().base64()
        for (value in listOf("%%% not Base64 %%%", sealedText)) {
            dataStore.edit {
                it[stringPreferencesKey("session")] = value
                it[stringPreferencesKey("device_private_key")] = value
            }
            assertNull(tokens().load())
            assertNull(raw("session"))
            assertNull(keys().current())
        }
        assertTrue("no waiting for those", waits.isEmpty())
    }

    @Test
    fun aMissingKeyCountsOnlyWhenEveryTrySaysSo() = runBlocking {
        // Up to Android 11 a Keystore service that is not running looks like a missing key.
        tokens().save(session)
        box.error = SecretKeyMissingException()
        box.failures = 2
        assertEquals(session, tokens().load())
        box.failures = 3
        assertNull(tokens().load())
    }

    @Test
    fun aFileThatCannotBeReadNowIsNotAnEmptyOne() = runBlocking {
        tokens().save(session)
        val pair = keys().getOrCreate()
        var errors = 0
        val shaky = object : DataStore<Preferences> by dataStore {
            override val data = flow {
                if (errors-- > 0) throw IOException("read error")
                emit(dataStore.data.first())
            }
        }
        errors = 2
        assertEquals(session, tokens(shaky).load())
        errors = 2
        assertEquals(pair.privateKey, keys(shaky).current()?.privateKey)
        errors = 3
        assertUnavailable { tokens(shaky).load() }
    }

    @Test
    fun sealingIsTriedAgainAndAFailureKeepsTheOldKey() = runBlocking {
        val pair = keys().getOrCreate()
        box.sealFails = true
        assertUnavailable { keys().replace() }
        assertUnavailable { tokens().save(session) }
        assertEquals(4, waits.size)
        assertEquals(pair.privateKey, keys().current()?.privateKey)
        val healing = DeviceKeyStore(dataStore, box, sleep = { box.sealFails = false })
        assertNotEquals(pair.privateKey, healing.replace().privateKey)
    }

    private suspend fun assertUnavailable(call: suspend () -> Any?) {
        try {
            call()
        } catch (e: SecretUnavailableException) {
            return
        }
        throw AssertionError("expected SecretUnavailableException")
    }

    // The session

    private fun account() = TestAccount(server.url("/").toString(), tokens())

    @Test
    fun theSessionStaysUnknownAndIsReadLater() = runBlocking {
        tokens().save(session)
        box.failures = Int.MAX_VALUE
        val account = account()
        account.repository.restoreIfNeeded()
        assertEquals(SessionState.Unknown, account.repository.state.value)
        // Neither "signed out" nor a request.
        assertEquals(ApiResult.UnexpectedResponse(null, null), account.repository.subscription())
        assertEquals(ApiResult.UnexpectedResponse(null, null), account.repository.vpnConfig("auto"))
        assertEquals(0, server.requestCount)
        assertNotNull("still stored", raw("session"))

        box.failures = 0
        server.enqueue(json(200, tokenPairJson("a2", "r2")))
        server.enqueue(json(200, SUBSCRIPTION_JSON))
        assertTrue("the next call reads it", account.repository.subscription() is ApiResult.Success)
        assertEquals(SessionState.SignedIn(session.user), account.repository.state.value)
        assertEquals("r2", tokens().load()?.refreshToken)
    }

    @Test
    fun theNextStartIsSignedIn() = runBlocking {
        tokens().save(session)
        box.failures = Int.MAX_VALUE
        account().repository.restoreIfNeeded()
        box.failures = 0
        val restarted = account().repository
        restarted.restoreIfNeeded()
        assertEquals(SessionState.SignedIn(session.user), restarted.state.value)
    }

    @Test
    fun aSessionThatIsGoneIsSignedOutAsBefore() = runBlocking {
        tokens().save(session)
        box.error = AEADBadTagException()
        box.failures = 1
        val repository = account().repository
        repository.restoreIfNeeded()
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertEquals(ErrorCodes.NOT_SIGNED_IN, (repository.subscription() as ApiResult.Failure).code)
    }

    @Test
    fun aSignInWhileItCannotBeReadWins() = runBlocking {
        tokens().save(session)
        box.failures = Int.MAX_VALUE
        val repository = account().repository
        repository.restoreIfNeeded()
        server.enqueue(json(200, loginJson("a9", "r9")))
        server.enqueue(json(200, profileJson(name = "New")))
        assertTrue(repository.signIn("rahim@example.com", "password123") is ApiResult.Success)
        box.failures = 0
        repository.restoreIfNeeded()
        repository.restore()
        assertEquals("New", repository.currentUser?.name)
        assertEquals("r9", tokens().load()?.refreshToken)
    }

    @Test
    fun loggingOutWhileItCannotBeReadForgetsIt() = runBlocking {
        tokens().save(session)
        box.failures = Int.MAX_VALUE
        val repository = account().repository
        repository.restoreIfNeeded()
        repository.signOut()
        assertEquals(SessionState.SignedOut, repository.state.value)
        assertNull(raw("session"))
        assertEquals(0, server.requestCount)
    }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    // The Keystore box

    /** The Keystore's key; [findErrors] and [missing] are answered before it. */
    private class FakeKeys : SealingKeys {
        var key: SecretKey? = null
        var created = 0
        var missing = 0
        var findError: Exception? = null

        override fun find(): SecretKey? {
            findError?.let { throw it }
            if (missing > 0) {
                missing--
                return null
            }
            return key
        }

        override fun create(): SecretKey {
            created++
            return SecretKeySpec(ByteArray(32) { (it + created).toByte() }, "AES").also { key = it }
        }

        var deleted = 0
        var deleteError: Exception? = null

        override fun delete() {
            deleteError?.let { throw it }
            deleted++
            key = null
            findError = null // it belonged to that key
        }
    }

    private val fakeKeys = FakeKeys()
    private var paused = 0
    private val keystoreBox = KeystoreSecretBox(fakeKeys) { paused++ }
    private val secret = byteArrayOf(1, 2, 3)

    @Test
    fun theBoxMakesItsKeyOnce() {
        val sealed = keystoreBox.seal(secret)
        assertArrayEquals(secret, keystoreBox.open(sealed))
        assertArrayEquals(secret, keystoreBox.open(keystoreBox.seal(secret)))
        assertEquals(1, fakeKeys.created)
    }

    @Test
    fun openingNeverMakesAKey() {
        val sealed = keystoreBox.seal(secret)
        fakeKeys.key = null
        assertThrows(SecretKeyMissingException::class.java) { keystoreBox.open(sealed) }
        assertEquals(1, fakeKeys.created)
    }

    @Test
    fun aKeyThatCannotBeReadNowIsNotReplaced() {
        val sealed = keystoreBox.seal(secret)
        for (error in listOf(ProviderException("busy"), notNow[4], IllegalArgumentException("from the Keystore"))) {
            fakeKeys.findError = error
            assertThrows(Exception::class.java) { keystoreBox.seal(secret) }
            // Not IllegalArgumentException: that would say the value is not from this box.
            val thrown = assertThrows(Exception::class.java) { keystoreBox.open(sealed) }
            assertTrue(thrown.toString(), thrown !is IllegalArgumentException && thrown !is SecretGoneException)
        }
        fakeKeys.findError = null
        // Missing at the first look only (the service was just starting).
        fakeKeys.missing = 1
        keystoreBox.seal(secret)
        assertEquals(1, fakeKeys.created)
        assertArrayEquals(secret, keystoreBox.open(sealed))
    }

    @Test
    fun aKeyThatIsLostForGoodIsReplacedWhenSealing() {
        val sealed = keystoreBox.seal(secret)
        val lost = UnrecoverableKeyException("User changed or deleted their auth credentials")
        fakeKeys.findError = lost
        assertEquals(lost, assertThrows(UnrecoverableKeyException::class.java) { keystoreBox.open(sealed) })
        assertEquals(1, fakeKeys.created)
        val again = keystoreBox.seal(secret)
        assertEquals(2, fakeKeys.created)
        fakeKeys.findError = null
        assertArrayEquals(secret, keystoreBox.open(again))
        assertThrows(AEADBadTagException::class.java) { keystoreBox.open(sealed) }
    }

    @Test
    fun aForeignOrShortValueIsNotFromThisBox() {
        assertThrows(IllegalArgumentException::class.java) { keystoreBox.open(byteArrayOf(1, 2)) }
        assertThrows(IllegalArgumentException::class.java) { keystoreBox.open(ByteArray(40)) }
        assertEquals(0, fakeKeys.created)
    }

    // A key that is damaged for good, although the Keystore reports it like a passing error

    private fun realTokens(store: DataStore<Preferences> = dataStore) =
        DataStoreTokenStore(store, keystoreBox, ApiClientFactory.json, sleep = { })

    private fun realKeys(store: DataStore<Preferences> = dataStore) = DeviceKeyStore(store, keystoreBox, sleep = { })

    @Test
    fun loggingOutRepairsADamagedKey() = runBlocking {
        realTokens().save(session)
        realKeys().getOrCreate()
        fakeKeys.findError = notNow[4]
        // A sign-in alone cannot help: nothing can be sealed, and the key is not touched.
        assertUnavailable { realTokens().save(session) }
        assertUnavailable { realKeys().replace() }
        assertEquals(0, fakeKeys.deleted)

        // Log out, in the menu's order.
        realTokens().clear()
        assertEquals("the device key is still there", 0, fakeKeys.deleted)
        realKeys().clear()
        assertEquals(1, fakeKeys.deleted)

        realTokens().save(session)
        val pair = realKeys().getOrCreate()
        assertEquals("kept across an app start", session, realTokens().load())
        assertEquals(pair.privateKey, realKeys().current()?.privateKey)
    }

    @Test
    fun theKeyStaysWhileAnotherValueIsSealedWithIt() = runBlocking {
        realTokens().save(session)
        realKeys().getOrCreate()
        realKeys().clear()
        assertEquals("a session that could not be cleared, or a new one", 0, fakeKeys.deleted)
        assertEquals(session, realTokens().load())
    }

    @Test
    fun aKeyThatCannotBeDeletedDoesNotStopTheLogOut() = runBlocking {
        realKeys().getOrCreate()
        fakeKeys.deleteError = KeyStoreException("Failed to delete entry")
        realKeys().clear()
        assertNull(raw("device_private_key"))
        assertNull(realKeys().current())
    }

    @Test
    fun aSignInDuringTheLogOutKeepsItsSession() = runBlocking {
        repeat(30) { round ->
            realTokens().clear()
            realKeys().getOrCreate()
            val start = CompletableDeferred<Unit>()
            val signIn = launch(Dispatchers.IO) {
                start.await()
                realTokens().save(session)
            }
            val logOut = launch(Dispatchers.IO) {
                start.await()
                realKeys().clear()
            }
            start.complete(Unit)
            signIn.join()
            logOut.join()
            assertEquals("round $round", session, realTokens().load())
        }
    }

    @Test
    fun aKeyIsNeverDeletedBetweenSealingAndStoring() = runBlocking {
        realKeys().getOrCreate()
        // The log-out arrives when the session is sealed, but not stored yet.
        val sealing = CompletableDeferred<Unit>()
        val box = object : SecretBox by keystoreBox {
            override fun seal(plain: ByteArray): ByteArray = keystoreBox.seal(plain).also {
                sealing.complete(Unit)
                Thread.sleep(200)
            }
        }
        val signIn = launch(Dispatchers.IO) { DataStoreTokenStore(dataStore, box, ApiClientFactory.json).save(session) }
        sealing.await()
        realKeys().clear()
        signIn.join()
        assertEquals(session, realTokens().load())
        assertEquals(0, fakeKeys.deleted)
    }
}
