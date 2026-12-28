/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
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

    /** Stores [plain] under [key]. If it cannot be sealed, the old value stays. */
    suspend fun write(key: Preferences.Key<String>, plain: ByteArray) {
        val encoded = seal(plain)
        dataStore.edit { it[key] = encoded }
    }

    private suspend fun seal(plain: ByteArray): String {
        var tries = 0
        while (true) {
            try {
                return withContext(crypto) { box.seal(plain).toByteString().base64() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (++tries == TRIES) throw SecretUnavailableException(e)
            }
            sleep(WAITS_MILLIS[tries - 1])
        }
    }

    companion object {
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
