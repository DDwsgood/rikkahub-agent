package me.rerere.rikkahub.data.credential

import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface CredentialKeyProvider {
    /** Returns the existing key without ever creating one. Used by every read path. */
    fun existingKeyOrNull(): SecretKey?

    /** Returns the existing key or creates one. Only used when writing a new state. */
    fun getOrCreateKey(): SecretKey
}

internal data class DecryptedCredential(
    val plaintext: ByteArray,
    val legacyFormat: Boolean,
)

internal interface CredentialCrypto {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): DecryptedCredential
}

/**
 * Versioned envelope written by the current store:
 *
 * `magic(8) | version(1) | aliasLen(1) | alias(UTF-8) | ivLen(1) | iv(12) | ciphertext+tag`
 *
 * The whole header (magic through IV) is authenticated as GCM AAD, so truncation, a version/alias
 * mismatch or wrong-key/corrupt ciphertext is detected as a credential failure instead of being
 * folded into an empty account state.
 */
internal object CredentialEnvelope {
    val MAGIC = byteArrayOf(
        0x52, 0x4B, 0x43, 0x52, 0x45, 0x44, 0x00, 0x00,
    ) // "RKCRED\0\0"
    const val VERSION = 2
    const val MAGIC_SIZE = 8
    const val IV_SIZE = 12
    const val TAG_LENGTH_BITS = 128
    const val TAG_SIZE = 16
    const val TRANSFORMATION = "AES/GCM/NoPadding"
}

internal class AesGcmCredentialCrypto(
    private val keyAlias: String,
    private val keyProvider: CredentialKeyProvider,
) : CredentialCrypto {
    override fun encrypt(plaintext: ByteArray): ByteArray {
        val key = keyProvider.getOrCreateKey()
        val cipher = Cipher.getInstance(CredentialEnvelope.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: error("AES-GCM cipher did not generate an IV")
        val header = buildHeader(keyAlias, iv)
        cipher.updateAAD(header)
        val ciphertext = cipher.doFinal(plaintext)
        return header + ciphertext
    }

    override fun decrypt(blob: ByteArray): DecryptedCredential {
        if (blob.size >= CredentialEnvelope.MAGIC_SIZE && hasMagic(blob)) {
            return decryptEnvelope(blob)
        }
        return decryptLegacy(blob)
    }

    private fun decryptEnvelope(blob: ByteArray): DecryptedCredential {
        val fixedMinimum = CredentialEnvelope.MAGIC_SIZE + 1 + 1 + 1 + CredentialEnvelope.IV_SIZE +
            CredentialEnvelope.TAG_SIZE
        if (blob.size < fixedMinimum) {
            throw CredentialCorruptException("truncated credential envelope")
        }
        var offset = CredentialEnvelope.MAGIC_SIZE
        val version = blob[offset++].toInt() and 0xFF
        if (version != CredentialEnvelope.VERSION) {
            throw CredentialUnsupportedFormatException("unsupported credential format version $version")
        }
        val aliasLength = blob[offset++].toInt() and 0xFF
        if (aliasLength == 0 || offset + aliasLength > blob.size) {
            throw CredentialCorruptException("invalid credential key alias field")
        }
        val alias = blob.copyOfRange(offset, offset + aliasLength).decodeToString()
        offset += aliasLength
        if (alias != keyAlias) {
            throw CredentialUnsupportedFormatException("credential key alias mismatch")
        }
        if (offset >= blob.size) throw CredentialCorruptException("missing credential IV length")
        val ivLength = blob[offset++].toInt() and 0xFF
        if (ivLength != CredentialEnvelope.IV_SIZE) {
            throw CredentialCorruptException("unsupported credential IV length")
        }
        if (offset + ivLength > blob.size) throw CredentialCorruptException("truncated credential IV")
        val iv = blob.copyOfRange(offset, offset + ivLength)
        offset += ivLength
        val ciphertext = blob.copyOfRange(offset, blob.size)
        if (ciphertext.size < CredentialEnvelope.TAG_SIZE) {
            throw CredentialCorruptException("truncated credential ciphertext")
        }
        val header = blob.copyOfRange(0, offset)
        val key = existingKeyOrThrow()
        val cipher = Cipher.getInstance(CredentialEnvelope.TRANSFORMATION)
        try {
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(CredentialEnvelope.TAG_LENGTH_BITS, iv),
            )
            cipher.updateAAD(header)
            val plaintext = cipher.doFinal(ciphertext)
            return DecryptedCredential(plaintext, legacyFormat = false)
        } catch (e: AEADBadTagException) {
            throw CredentialCorruptException("credential authentication failed", e)
        } catch (e: GeneralSecurityException) {
            throw CredentialCorruptException("credential decryption failed", e)
        }
    }

    /** Legacy format is the bare `iv(12) | ciphertext+tag` layout written by older versions. */
    private fun decryptLegacy(blob: ByteArray): DecryptedCredential {
        if (blob.size < CredentialEnvelope.IV_SIZE + CredentialEnvelope.TAG_SIZE) {
            throw CredentialCorruptException("truncated legacy credential")
        }
        val iv = blob.copyOfRange(0, CredentialEnvelope.IV_SIZE)
        val ciphertext = blob.copyOfRange(CredentialEnvelope.IV_SIZE, blob.size)
        val key = existingKeyOrThrow()
        val cipher = Cipher.getInstance(CredentialEnvelope.TRANSFORMATION)
        try {
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(CredentialEnvelope.TAG_LENGTH_BITS, iv),
            )
            val plaintext = cipher.doFinal(ciphertext)
            return DecryptedCredential(plaintext, legacyFormat = true)
        } catch (e: AEADBadTagException) {
            throw CredentialCorruptException("legacy credential authentication failed", e)
        } catch (e: GeneralSecurityException) {
            throw CredentialCorruptException("legacy credential decryption failed", e)
        }
    }

    private fun existingKeyOrThrow(): SecretKey {
        val key = try {
            keyProvider.existingKeyOrNull()
        } catch (e: Exception) {
            throw CredentialKeyUnavailableException("credential key could not be loaded", e)
        }
        return key ?: throw CredentialKeyUnavailableException("credential key is missing")
    }

    private fun buildHeader(alias: String, iv: ByteArray): ByteArray {
        val aliasBytes = alias.toByteArray(Charsets.UTF_8)
        require(aliasBytes.isNotEmpty() && aliasBytes.size <= 0xFF) { "Invalid credential key alias length" }
        require(iv.size <= 0xFF) { "Invalid credential IV length" }
        val header = ByteArray(
            CredentialEnvelope.MAGIC_SIZE + 2 + aliasBytes.size + 1 + iv.size,
        )
        var offset = 0
        System.arraycopy(CredentialEnvelope.MAGIC, 0, header, offset, CredentialEnvelope.MAGIC_SIZE)
        offset += CredentialEnvelope.MAGIC_SIZE
        header[offset++] = CredentialEnvelope.VERSION.toByte()
        header[offset++] = aliasBytes.size.toByte()
        System.arraycopy(aliasBytes, 0, header, offset, aliasBytes.size)
        offset += aliasBytes.size
        header[offset++] = iv.size.toByte()
        System.arraycopy(iv, 0, header, offset, iv.size)
        return header
    }

    private fun hasMagic(blob: ByteArray): Boolean {
        for (index in CredentialEnvelope.MAGIC.indices) {
            if (blob[index] != CredentialEnvelope.MAGIC[index]) return false
        }
        return true
    }
}
