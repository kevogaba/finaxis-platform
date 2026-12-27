package com.finaxis.platform.common.documents

import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The object format `AES-256-GCM/v1` (ADR 0062 P2): `nonce || ciphertext || tag` under a key of the
 * object's own, with the format, tenant, object id and content type as associated data, so bytes
 * moved to another object, tenant or type do not open. One operation over at most 10 MiB.
 */
internal object DocumentCipher {
    const val FORMAT = "AES-256-GCM/v1"
    const val KEY_BYTES = 32
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16

    /** What the stored form adds to the plaintext. */
    const val OVERHEAD_BYTES = NONCE_BYTES + TAG_BYTES

    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)

    fun seal(
        key: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = cipher(Cipher.ENCRYPT_MODE, key, nonce, aad)
        return nonce + cipher.doFinal(plaintext)
    }

    /** The plaintext, or `null` when [stored] does not authenticate. */
    fun open(
        key: ByteArray,
        aad: ByteArray,
        stored: ByteArray,
    ): ByteArray? =
        if (stored.size < OVERHEAD_BYTES) {
            null
        } else {
            runCatching {
                cipher(Cipher.DECRYPT_MODE, key, stored.copyOfRange(0, NONCE_BYTES), aad)
                    .doFinal(stored, NONCE_BYTES, stored.size - NONCE_BYTES)
            }.getOrNull()
        }

    fun associatedData(
        organisationId: UUID,
        id: UUID,
        contentType: String,
    ): ByteArray =
        "finaxis/stored-object|$FORMAT|$organisationId|$id|$contentType".toByteArray(Charsets.UTF_8)

    private fun cipher(
        mode: Int,
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
    ): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                mode,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BYTES * Byte.SIZE_BITS, nonce),
            )
            updateAAD(aad)
        }
}
