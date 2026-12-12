/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.api.ApiClientFactory
import org.amnezia.awg.account.session.AccountKind
import org.amnezia.awg.account.session.AccountUser
import org.amnezia.awg.account.session.StoredSession
import org.amnezia.awg.account.store.DataStoreTokenStore
import org.amnezia.awg.account.store.SecretBox
import org.amnezia.awg.account.store.UnencryptedSecretBox
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataStoreTokenStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun stop() = scope.cancel()

    private val session = StoredSession(
        "refresh-secret-value",
        AccountUser("u1", AccountKind.CARD, cardLast4 = "0002"),
    )

    private fun dataStore() = PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("account.preferences_pb") }

    /** Reversible scrambling that stands in for the Keystore box, so the test can see sealing happened. */
    private class XorBox(private val scheme: Byte) : SecretBox {
        override fun seal(plain: ByteArray) = byteArrayOf(scheme) + plain.map { (it.toInt() xor 0x5a).toByte() }
        override fun open(sealed: ByteArray): ByteArray {
            require(sealed[0] == scheme)
            return sealed.copyOfRange(1, sealed.size).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        }
    }

    @Test
    fun roundTrip() = runBlocking {
        val store = DataStoreTokenStore(dataStore(), XorBox(7), ApiClientFactory.json, Dispatchers.Unconfined)
        assertNull(store.load())
        store.save(session)
        assertEquals(session, store.load())
        store.clear()
        assertNull(store.load())
    }

    @Test
    fun theTokenIsNotWrittenInClear() = runBlocking {
        val store = DataStoreTokenStore(dataStore(), XorBox(7), ApiClientFactory.json, Dispatchers.Unconfined)
        store.save(session)
        val bytes = folder.root.resolve("account.preferences_pb").readBytes().decodeToString()
        assertFalse(bytes.contains("refresh-secret-value"))
    }

    @Test
    fun unreadableValueIsDeletedAndMeansNoSession() = runBlocking {
        val dataStore = dataStore()
        DataStoreTokenStore(dataStore, XorBox(7), ApiClientFactory.json, Dispatchers.Unconfined).save(session)
        // A different scheme (as after a lost Keystore key) cannot open it.
        val other = DataStoreTokenStore(dataStore, XorBox(8), ApiClientFactory.json, Dispatchers.Unconfined)
        assertNull(other.load())
        assertNull("deleted, so the original box no longer finds it",
            DataStoreTokenStore(dataStore, XorBox(7), ApiClientFactory.json, Dispatchers.Unconfined).load())
    }

    @Test
    fun unencryptedBoxIsMarked() {
        val box = UnencryptedSecretBox()
        val sealed = box.seal(byteArrayOf(1, 2, 3))
        assertEquals(0.toByte(), sealed[0])
        assertArrayEquals(byteArrayOf(1, 2, 3), box.open(sealed))
    }
}
