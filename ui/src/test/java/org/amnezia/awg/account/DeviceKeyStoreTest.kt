/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.amnezia.awg.account.store.DataStoreCoreDeviceStore
import org.amnezia.awg.account.store.DeviceKeyStore
import org.amnezia.awg.account.store.SecretBox
import org.amnezia.awg.account.store.SelectedLocationStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceKeyStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun stop() = scope.cancel()

    private val file get() = folder.root.resolve("account.preferences_pb")

    private fun dataStore() = PreferenceDataStoreFactory.create(scope = scope) { file }

    /** Reversible scrambling that stands in for the Keystore box. */
    private class XorBox(private val scheme: Byte) : SecretBox {
        override fun seal(plain: ByteArray) = byteArrayOf(scheme) + plain.map { (it.toInt() xor 0x5a).toByte() }
        override fun open(sealed: ByteArray): ByteArray {
            require(sealed[0] == scheme)
            return sealed.copyOfRange(1, sealed.size).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        }
    }

    @Test
    fun theKeyIsCreatedOnceAndKept() = runBlocking {
        val dataStore = dataStore()
        val store = DeviceKeyStore(dataStore, XorBox(7), Dispatchers.Unconfined)
        val first = store.getOrCreate()
        assertEquals(first.privateKey, store.getOrCreate().privateKey)
        assertEquals(first.publicKey.toBase64(), store.current()?.publicKey?.toBase64())
        assertEquals(first.privateKey, DeviceKeyStore(dataStore, XorBox(7), Dispatchers.Unconfined).getOrCreate().privateKey)
    }

    @Test
    fun concurrentCallersGetTheSameKey() = runBlocking {
        val store = DeviceKeyStore(dataStore(), XorBox(7), Dispatchers.Unconfined)
        val keys = (1..8).map { async(Dispatchers.IO) { store.getOrCreate().publicKey.toBase64() } }.awaitAll()
        assertEquals(1, keys.toSet().size)
    }

    @Test
    fun thePrivateKeyIsNotWrittenInClear() = runBlocking {
        val pair = DeviceKeyStore(dataStore(), XorBox(7), Dispatchers.Unconfined).getOrCreate()
        assertFalse(file.readBytes().decodeToString().contains(pair.privateKey.toBase64()))
    }

    @Test
    fun clearAndUnreadableKeysMakeANewKey() = runBlocking {
        val dataStore = dataStore()
        val store = DeviceKeyStore(dataStore, XorBox(7), Dispatchers.Unconfined)
        val first = store.getOrCreate()
        store.clear()
        val second = store.getOrCreate()
        assertNotEquals(first.privateKey, second.privateKey)
        // A box that cannot open the stored value (lost Keystore key) gets a fresh pair.
        val third = DeviceKeyStore(dataStore, XorBox(8), Dispatchers.Unconfined).getOrCreate()
        assertNotEquals(second.privateKey, third.privateKey)
    }

    @Test
    fun replaceStoresANewPair() = runBlocking {
        val dataStore = dataStore()
        val store = DeviceKeyStore(dataStore, XorBox(7), Dispatchers.Unconfined)
        val first = store.getOrCreate()
        val second = store.replace()
        assertNotEquals(first.privateKey, second.privateKey)
        assertEquals(second.privateKey, store.current()?.privateKey)
        assertEquals(second.privateKey, DeviceKeyStore(dataStore, XorBox(7), Dispatchers.Unconfined).getOrCreate().privateKey)
    }

    @Test
    fun coreDevice() = runBlocking {
        val store = DataStoreCoreDeviceStore(dataStore())
        assertNull(store.get())
        store.set(CoreDevice("dev-1", TEST_PUBLIC_KEY))
        assertEquals(CoreDevice("dev-1", TEST_PUBLIC_KEY), store.get())
        assertNull("nothing to prepare without a sign-in", store.prepareAccount())
        store.setPrepareAccount("u1")
        assertEquals("u1", store.prepareAccount())
        assertEquals("the device stays", "dev-1", store.get()?.id)
        store.setPrepareAccount(null)
        assertNull(store.prepareAccount())
        store.setRegisteringKey("key-2")
        assertEquals("key-2", store.registeringKey())
        store.set(CoreDevice("dev-2", "key-2"))
        assertNull("a stored device ends its registration", store.registeringKey())
        store.setPrepareAccount("u1")
        store.setRegisteringKey("key-3")
        assertEquals(emptyList<String>(), store.earlierKeys())
        store.clear(leftKey = "key-3")
        assertNull(store.get())
        assertEquals("kept for the next sign-in", listOf("key-3"), store.earlierKeys())
        store.set(CoreDevice("dev-3", "key-3"))
        assertEquals("found again", emptyList<String>(), store.earlierKeys())
        store.setPrepareAccount("u1")
        store.setRegisteringKey("key-3")
        store.clear()
        assertNull(store.get())
        assertNull(store.registeringKey())
        assertNull("sign-out and a removed phone leave nothing to prepare", store.prepareAccount())
    }

    @Test
    fun theLastFiveEarlierKeysAreKeptNewestFirst() = runBlocking {
        val dataStore = dataStore()
        val store = DataStoreCoreDeviceStore(dataStore)
        for (n in 1..6) store.clear(leftKey = "key-$n=")
        val stored = DataStoreCoreDeviceStore(dataStore)
        assertEquals("the oldest is pushed out", listOf("key-6=", "key-5=", "key-4=", "key-3=", "key-2="), stored.earlierKeys())
        store.clear(leftKey = "key-4=")
        assertEquals("not twice", listOf("key-4=", "key-6=", "key-5=", "key-3=", "key-2="), stored.earlierKeys())
        store.set(CoreDevice("dev", "key-6="))
        store.forgetEarlierKey("key-3=")
        store.forgetEarlierKey("unknown")
        store.clear()
        assertEquals("the others stay", listOf("key-4=", "key-5=", "key-2="), stored.earlierKeys())
        listOf("key-4=", "key-5=", "key-2=").forEach { store.forgetEarlierKey(it) }
        assertEquals(emptyList<String>(), stored.earlierKeys())
        assertTrue("nothing is left in the file", dataStore.data.first().asMap().isEmpty())
    }

    @Test
    fun selectedLocation() = runBlocking {
        val store = SelectedLocationStore(dataStore())
        assertEquals(SelectedLocationStore.AUTO, store.get())
        store.set("DE")
        assertEquals("de", store.get())
        store.set("us-east")
        assertEquals("us-east", store.get())
        store.set("AUTO")
        assertEquals(SelectedLocationStore.AUTO, store.get())
        store.set("Germany")
        assertEquals(SelectedLocationStore.AUTO, store.get())
        store.set("sg")
        store.clear()
        assertEquals(SelectedLocationStore.AUTO, store.get())
    }
}
