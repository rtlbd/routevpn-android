/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.store

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM with a key that lives in the Android Keystore and never leaves it. The key does
 * not require user authentication: Always-on VPN and boot reconnect run without the user.
 *
 * Sealed layout: scheme byte (1), 12-byte IV, ciphertext with the 16-byte GCM tag.
 *
 * Only [seal] makes a key, and only when there is none or the old one is lost for good: a new key
 * makes everything sealed before unreadable for ever. [forgetKey] is for after sign-out. A Keystore that does not answer now fails the
 * call and changes nothing.
 */
@RequiresApi(Build.VERSION_CODES.M)
class KeystoreSecretBox internal constructor(
    private val keys: SealingKeys,
    private val pause: (Long) -> Unit,
) : SecretBox {
    constructor(alias: String = DEFAULT_ALIAS) : this(KeystoreSealingKeys(alias), Thread::sleep)

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = sealingCipher()
        val iv = cipher.iv
        check(iv.size == IV_LENGTH) { "unexpected IV length ${iv.size}" }
        return byteArrayOf(SCHEME) + iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        require(sealed.size > 1 + IV_LENGTH && sealed[0] == SCHEME) { "not a Keystore-sealed value" }
        try {
            val key = keys.find() ?: throw SecretKeyMissingException()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 1, IV_LENGTH))
            return cipher.doFinal(sealed, 1 + IV_LENGTH, sealed.size - 1 - IV_LENGTH)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SecretGoneException("the key was invalidated", e)
        } catch (e: IllegalArgumentException) {
            // From the Keystore, not about the value: that was checked above.
            throw ProviderException(e)
        }
    }

    @Synchronized
    override fun forgetKey() = keys.delete()

    /** One at a time: two callers must not make two keys. */
    @Synchronized
    private fun sealingCipher(): Cipher {
        val key = try {
            keys.find() ?: findAgain()
        } catch (e: UnrecoverableKeyException) {
            if (e.cause != null) throw e // Another Keystore error, see SealedValues.
            null
        }
        return try {
            encryptWith(key ?: keys.create())
        } catch (e: KeyPermanentlyInvalidatedException) {
            encryptWith(keys.create())
        }
    }

    /**
     * Up to Android 11 the Keystore also says "no such key" while its service is not running. A key
     * made then would replace the real one, so it must be missing twice.
     */
    private fun findAgain(): SecretKey? {
        pause(SECOND_LOOK_MILLIS)
        return keys.find()
    }

    private fun encryptWith(key: SecretKey) = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }

    private companion object {
        const val DEFAULT_ALIAS = "routevpn_account_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val SCHEME: Byte = 1
        const val IV_LENGTH = 12
        const val TAG_BITS = 128
        const val SECOND_LOOK_MILLIS = 200L
    }
}

/** The AES key behind [KeystoreSecretBox]. */
internal interface SealingKeys {
    /** The key, or null if there is none; throws if it cannot be read. */
    fun find(): SecretKey?

    /** Makes a new key in place of the old one, if any. */
    fun create(): SecretKey

    /** Deletes the key, also one that [find] cannot read; nothing if there is none. */
    fun delete()
}

/** [SealingKeys] in the Android Keystore under [alias]. */
@RequiresApi(Build.VERSION_CODES.M)
private class KeystoreSealingKeys(private val alias: String) : SealingKeys {
    override fun find(): SecretKey? =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.getKey(alias, null) as? SecretKey

    override fun create(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    override fun delete() = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(alias)

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}
