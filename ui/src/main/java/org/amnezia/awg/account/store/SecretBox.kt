/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import java.security.GeneralSecurityException

/**
 * Seals small secrets (the stored session) before they are written to disk. The first byte of a
 * sealed value names the scheme, so a value written by one scheme is never misread by another.
 */
interface SecretBox {
    fun seal(plain: ByteArray): ByteArray

    /**
     * Throws if [sealed] cannot be opened: `IllegalArgumentException` if this box did not produce it,
     * [SecretGoneException] if its key is lost, `AEADBadTagException` if it was changed. Those are for
     * good; anything else says only that it did not work now ([SealedValues] tells them apart).
     */
    fun open(sealed: ByteArray): ByteArray

    /**
     * Deletes the key: everything this box has sealed is lost, and the next [seal] makes a new one.
     * Only [SealedValues.forgetKeyIfUnused] calls it.
     */
    fun forgetKey() = Unit
}

/** The key that sealed a value is lost for good: the value can never be opened again. */
open class SecretGoneException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)

/**
 * The key store has no such key. Android 6 to 11 say so as well while the Keystore service is not
 * running, so it counts only when every try says it.
 */
class SecretKeyMissingException : SecretGoneException("the key does not exist")

/**
 * A stored secret could not be read (or written) now, for example because the Android Keystore is
 * busy. It is still stored, unchanged: try again later, and treat it neither as missing nor as lost.
 */
class SecretUnavailableException(cause: Throwable?) : Exception("a stored secret is not available now", cause)

/**
 * For Android 5.0–5.1 (API 21–22), where the Keystore cannot hold AES keys
 * (`KeyGenParameterSpec` needs API 23). Values are stored as they are, in the app-private
 * DataStore file: the same protection the tunnel configs (`FileConfigStore`) have on every
 * version. It does not encrypt; the name says so on purpose.
 */
class UnencryptedSecretBox : SecretBox {
    override fun seal(plain: ByteArray): ByteArray = byteArrayOf(SCHEME) + plain

    override fun open(sealed: ByteArray): ByteArray {
        require(sealed.isNotEmpty() && sealed[0] == SCHEME) { "not an unencrypted value" }
        return sealed.copyOfRange(1, sealed.size)
    }

    private companion object {
        const val SCHEME: Byte = 0
    }
}
