package com.finaxis.platform.common.datakeys

import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The [TenantDataCipher] (#505, ADR 0060 D11): AES-256-GCM under the tenant's data key, unwrapped
 * from its stored form through [KeyEncryptionKeys] for the duration of one call.
 *
 * Each encrypt draws a fresh 12-byte nonce and binds the associated data
 * `finaxis/tenant-data/v1|<organisationId>|<keyVersion>|<context>`, so an envelope opens only for
 * the tenant, version and context it was sealed under. The unwrapped key is zeroed in a `finally`
 * and never cached (decision G), so a destroyed version stops decrypting at once. Zeroing is best
 * effort: `SecretKeySpec` and the JCE keep their own copies of the key bytes, which this class
 * cannot reach.
 *
 * A write (`encrypt`, `reencrypt`) reads the active version with
 * [TenantDataKeyStore.findActiveForShare], so a rotation waits for it to commit, and no ciphertext
 * lands under a version after that version is retired and destroyed. A write that races a rotation
 * can instead fail with [TenantDataKeyMissingException] (the version it read is no longer active
 * once its lock is granted): that is transient, and the caller retries its transaction. Decryption
 * reads without the lock, because it writes nothing.
 *
 * Refuses, before any key is read, a context outside `^[a-z][a-z0-9_.:-]{0,199}$` and a tenant
 * outside the current [TenantDataScope]. A failure carries the tenant and version at most, never a
 * plaintext, a key or the envelope.
 */
@Component
class AesGcmTenantDataCipher(
    private val store: TenantDataKeyStore,
    private val keks: KeyEncryptionKeys,
) : TenantDataCipher {
    private val random = SecureRandom()

    override fun encrypt(
        organisationId: UUID,
        context: String,
        plaintext: ByteArray,
    ): String {
        requireContext(context)
        TenantDataScope.requireUsableFor(organisationId)
        val active =
            store.findActiveForShare(organisationId)
                ?: throw TenantDataKeyMissingException(
                    "Tenant $organisationId has no active data key.",
                )
        val version = active.metadata.keyVersion
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val sealed =
            withDataKey(organisationId, active) { dek ->
                seal(dek, nonce, associatedData(organisationId, version, context), plaintext)
            }
        return TenantCiphertext.encode(version, nonce + sealed)
    }

    override fun decrypt(
        organisationId: UUID,
        context: String,
        envelope: String,
    ): ByteArray {
        requireContext(context)
        val version = TenantCiphertext.keyVersionOf(envelope)
        val payload = TenantCiphertext.payloadOf(envelope)
        TenantDataScope.requireUsableFor(organisationId)
        val stored =
            store.find(organisationId, version)
                ?: throw TenantDataKeyMissingException(
                    "Tenant $organisationId has no data key version $version.",
                )
        return withDataKey(organisationId, stored) { dek ->
            open(organisationId, dek, payload, associatedData(organisationId, version, context))
        }
    }

    override fun reencrypt(
        organisationId: UUID,
        context: String,
        envelope: String,
    ): String {
        requireContext(context)
        TenantDataScope.requireUsableFor(organisationId)
        val active =
            store.findActiveForShare(organisationId)
                ?: throw TenantDataKeyMissingException(
                    "Tenant $organisationId has no active data key.",
                )
        if (TenantCiphertext.keyVersionOf(envelope) == active.metadata.keyVersion) {
            return envelope
        }
        val plaintext = decrypt(organisationId, context, envelope)
        return try {
            encrypt(organisationId, context, plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    /** Unwraps [stored]'s key, runs [block] with it, and zeroes it, whatever [block] does. */
    private fun <T> withDataKey(
        organisationId: UUID,
        stored: StoredTenantDataKey,
        block: (ByteArray) -> T,
    ): T {
        val wrapped =
            stored.wrappedKey ?: throw destroyed(organisationId, stored.metadata.keyVersion)
        val dek =
            keks.unwrap(
                organisationId,
                stored.metadata.keyVersion,
                WrappedDataKey(wrapped, stored.metadata.kekReference),
            )
        return try {
            block(dek)
        } finally {
            dek.fill(0)
        }
    }

    private fun destroyed(
        organisationId: UUID,
        keyVersion: Int,
    ) = TenantDataKeyDestroyedException(
        "Tenant $organisationId data key version $keyVersion is destroyed.",
    )

    private fun seal(
        dek: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray =
        // No cause is passed on: a failure must not carry the key or the plaintext.
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(dek, KEY_ALGORITHM),
                GCMParameterSpec(TAG_BITS, nonce),
            )
            cipher.updateAAD(aad)
            cipher.doFinal(plaintext)
        }.getOrElse { throw TenantDataCipherException("Tenant data could not be encrypted.") }

    private fun open(
        organisationId: UUID,
        dek: ByteArray,
        payload: ByteArray,
        aad: ByteArray,
    ): ByteArray =
        // A refused tag (another tenant, context or version, or altered bytes) has no cause, so no
        // stack trace carries the bytes the failed authentication read.
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(dek, KEY_ALGORITHM),
                GCMParameterSpec(TAG_BITS, payload.copyOfRange(0, NONCE_BYTES)),
            )
            cipher.updateAAD(aad)
            cipher.doFinal(payload.copyOfRange(NONCE_BYTES, payload.size))
        }.getOrElse {
            throw TenantDataDecryptionException(
                "Tenant $organisationId data could not be decrypted.",
            )
        }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_ALGORITHM = "AES"
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
        val CONTEXT_PATTERN = Regex("^[a-z][a-z0-9_.:-]{0,199}$")

        fun requireContext(context: String) {
            require(CONTEXT_PATTERN.matches(context)) {
                "A tenant data context must start with a lower-case letter and use lower-case " +
                    "letters, digits, '_', '.', ':' or '-', at most 200 characters."
            }
        }

        fun associatedData(
            organisationId: UUID,
            keyVersion: Int,
            context: String,
        ): ByteArray =
            "finaxis/tenant-data/v1|$organisationId|$keyVersion|$context".toByteArray(
                Charsets.UTF_8,
            )
    }
}
