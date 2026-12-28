/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException

/**
 * Values sealed by [box], as Base64 in a DataStore. The one place that decides what a failure means:
 * the value is lost for good ([Stored.Gone]), or it cannot be read now ([SecretUnavailableException],
 * after [TRIES] tries within about a second). When in doubt it is the second: what the caller then
 * deletes or replaces cannot be brought back.
 */
internal class SealedValues(
    private val dataStore: DataStore<Preferences>,
    private val box: SecretBox,
    private val crypto: CoroutineDispatcher,
    private val sleep: suspend (Long) -> Unit,
) {
    sealed interface Stored<out T> {
        data object None : Stored<Nothing>

        class Value<T>(val value: T) : Stored<T>

        class Gone(val cause: Exception) : Stored<Nothing>
    }

    /** The value under [key], read by [parse] (whose failure means a damaged value). */
    suspend fun <T> read(key: Preferences.Key<String>, parse: (ByteArray) -> T): Stored<T> {
        val failures = mutableListOf<Exception>()
        while (failures.size < TRIES) {
            if (failures.isNotEmpty()) sleep(WAITS_MILLIS[failures.size - 1])
            // Judged where it happens: on its way through withContext an exception may get a new cause.
            val result = try {
                val encoded = dataStore.data.first()[key] ?: return Stored.None
                withContext(crypto) { open(encoded, parse) }
            } catch (e: IOException) {
                Attempt.NotNow(e) // The file, not the value.
            }
            when (result) {
                is Attempt.Done -> return result.stored
                is Attempt.NotNow -> failures += result.cause
            }
        }
        val last = failures.last()
        if (failures.all { it is SecretKeyMissingException }) return Stored.Gone(last)
        throw SecretUnavailableException(last)
    }

    private sealed interface Attempt<out T> {
        class Done<T>(val stored: Stored<T>) : Attempt<T>

        class NotNow(val cause: Exception) : Attempt<Nothing>
    }

    private fun <T> open(encoded: String, parse: (ByteArray) -> T): Attempt<T> {
        val plain = try {
            box.open(requireNotNull(encoded.decodeBase64()) { "not Base64" }.toByteArray())
        } catch (e: Exception) {
            return if (isGoneForGood(e)) Attempt.Done(Stored.Gone(e)) else Attempt.NotNow(e)
        }
        return Attempt.Done(
            try {
                Stored.Value(parse(plain))
            } catch (e: Exception) {
                Stored.Gone(e)
            },
        )
    }

    /**
     * Stores [plain] under [key]. If it cannot be sealed, the old value stays. Sealed inside the
     * DataStore's own transaction, so [forgetKeyIfUnused] never deletes the key in between.
     */
    suspend fun write(key: Preferences.Key<String>, plain: ByteArray) {
        check(key in KEYS) { "not one of the sealed values" }
        var tries = 0
        while (true) {
            var failure: Exception? = null
            dataStore.edit { prefs ->
                try {
                    prefs[key] = withContext(crypto) { box.seal(plain).toByteString().base64() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                }
            }
            val cause = failure ?: return
            if (++tries == TRIES) throw SecretUnavailableException(cause)
            sleep(WAITS_MILLIS[tries - 1])
        }
    }

    /**
     * After sign-out or account deletion: deletes the box's key if nothing sealed with it is stored
     * any more. A key that is damaged for good can look like a passing error ([isGoneForGood]) and
     * would otherwise fail every later sign-in too; the next one gets a new key. A sign-in at the same
     * time either has stored its value before this (the key stays) or seals with the new key. Best
     * effort: a failure is only logged.
     */
    suspend fun forgetKeyIfUnused(log: (String, Throwable?) -> Unit) {
        try {
            dataStore.edit { prefs -> if (KEYS.none { it in prefs }) withContext(crypto) { box.forgetKey() } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Could not delete the Keystore key", e)
        }
    }

    companion object {
        val SESSION = stringPreferencesKey("session")
        val DEVICE_KEY = stringPreferencesKey("device_private_key")

        /** Every value sealed with the box's key. A new one belongs here ([forgetKeyIfUnused]). */
        private val KEYS = setOf(SESSION, DEVICE_KEY)

        private const val TRIES = 3
        private val WAITS_MILLIS = longArrayOf(200, 600)

        /**
         * `IllegalArgumentException`: not a value of this box. An [UnrecoverableKeyException] counts
         * only without a cause: `AndroidKeyStoreProvider` puts every other Keystore error (locked,
         * system error) into one as well, then with the `KeyStoreException` as its cause.
         */
        private fun isGoneForGood(e: Exception): Boolean = when (e) {
            is SecretKeyMissingException -> false
            is SecretGoneException, is AEADBadTagException, is IllegalArgumentException -> true
            is UnrecoverableKeyException -> e.cause == null
            else -> false
        }
    }
}
