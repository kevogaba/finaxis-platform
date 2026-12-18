package com.finaxis.platform.common.datakeys.adapter.outbound.kek

import com.finaxis.platform.common.datakeys.DataKeyProperties
import com.finaxis.platform.common.datakeys.DataKeyUnwrapException
import com.finaxis.platform.common.datakeys.DataKeyWrapException
import com.finaxis.platform.common.datakeys.KeyEncryptionKeyUnavailableException
import com.finaxis.platform.common.datakeys.KeyEncryptionKeys
import com.finaxis.platform.common.datakeys.WrappedDataKey
import com.finaxis.platform.common.datakeys.decodeKeyEncryptionKey
import org.springframework.stereotype.Component
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The key-encryption key port served from configuration (#505, ADR 0060 D11): the keys in
 * [DataKeyProperties.Kek] wrap and unwrap tenant data keys with AES-256-GCM.
 *
 * Each wrap is `nonce || ciphertext || tag` (60 bytes for a 32-byte key) under a fresh 12-byte
 * random nonce, with associated data `finaxis/tenant-dek/v1|<organisationId>|<keyVersion>`, so the
 * same bytes fail to unwrap under another tenant or version. The current key is named
 * `config:<currentId>` on every row it wraps; a retired key is named the same way and still
 * unwraps what it wrapped.
 *
 * The decoded keys are held only as [SecretKeySpec]s, which copy the bytes, and the decoded
 * arrays are zeroed here. [toString] shows the reference of the current key and never a key.
 *
 * Why a configured KEK and not a `@Bean`: no Spring Boot property holds a KEK, so the keys come
 * from [DataKeyProperties] (the `finaxis.security.data-keys.kek.*` properties) and the bean is this
 * `@Component` over them. A production KMS adapter implements the same [KeyEncryptionKeys] port,
 * wraps and unwraps through the KMS with the same associated data, and records `kms:<key name>` as
 * its reference, so a caller and a row never change shape.
 */
@Component
class ConfiguredKeyEncryptionKeys(
    properties: DataKeyProperties,
) : KeyEncryptionKeys {
    private val currentReference: String = reference(properties.kek.currentId)
    private val keys: Map<String, SecretKeySpec> = buildKeys(properties.kek)
    private val random = SecureRandom()

    override fun currentReference(): String = currentReference

    override fun wrap(
        organisationId: UUID,
        keyVersion: Int,
        dataKey: ByteArray,
    ): WrappedDataKey {
        require(dataKey.size == DATA_KEY_BYTES) { "A tenant data key must be 32 bytes." }
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val sealed =
            seal(nonce, organisationId, keyVersion, dataKey) ?: throw DataKeyWrapException()
        return WrappedDataKey(nonce + sealed, currentReference)
    }

    override fun unwrap(
        organisationId: UUID,
        keyVersion: Int,
        wrapped: WrappedDataKey,
    ): ByteArray {
        val key =
            keys[wrapped.kekReference]
                ?: throw KeyEncryptionKeyUnavailableException(wrapped.kekReference)
        return open(key, organisationId, keyVersion, wrapped.wrappedKey)
            ?: throw DataKeyUnwrapException()
    }

    /**
     * Seals [dataKey] under the current key, or returns `null` when the cipher refuses. The cause
     * is not carried out: a refusal is a property of the configured key, and no stack may hold
     * bytes.
     */
    private fun seal(
        nonce: ByteArray,
        organisationId: UUID,
        keyVersion: Int,
        dataKey: ByteArray,
    ): ByteArray? =
        refusedAsNull({ it is GeneralSecurityException }) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                keys.getValue(currentReference),
                GCMParameterSpec(TAG_BITS, nonce),
            )
            cipher.updateAAD(associatedData(organisationId, keyVersion))
            cipher.doFinal(dataKey)
        }

    /**
     * Opens `nonce || ciphertext || tag`, or returns `null` for a short input, a refused tag (wrong
     * tenant, wrong version, altered bytes) or a malformed parameter. Only those failures are
     * mapped; any other exception propagates unchanged.
     */
    private fun open(
        key: SecretKeySpec,
        organisationId: UUID,
        keyVersion: Int,
        bytes: ByteArray,
    ): ByteArray? =
        if (bytes.size < NONCE_BYTES + TAG_BYTES) {
            null
        } else {
            refusedAsNull({ it is GeneralSecurityException || it is IllegalArgumentException }) {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key,
                    GCMParameterSpec(TAG_BITS, bytes.copyOfRange(0, NONCE_BYTES)),
                )
                cipher.updateAAD(associatedData(organisationId, keyVersion))
                cipher.doFinal(bytes.copyOfRange(NONCE_BYTES, bytes.size))
            }
        }

    /**
     * Runs [block]; a failure that [isRefusal] accepts becomes `null`, and every other failure is
     * rethrown unchanged. Written with `runCatching` rather than a `catch` clause, so the refusal
     * is an explicit decision and nothing is swallowed by accident.
     */
    private inline fun <T : Any> refusedAsNull(
        isRefusal: (Throwable) -> Boolean,
        block: () -> T,
    ): T? {
        val outcome = runCatching(block)
        val failure = outcome.exceptionOrNull() ?: return outcome.getOrNull()
        if (isRefusal(failure)) return null
        throw failure
    }

    /** Shows the current reference only: no key or wrapped byte is part of the string. */
    override fun toString(): String =
        "ConfiguredKeyEncryptionKeys(currentReference=$currentReference, keys=[redacted])"

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val DATA_KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        const val TAG_BITS = 128
        const val KEY_ALGORITHM = "AES"

        fun reference(id: String): String = "config:$id"

        fun buildKeys(kek: DataKeyProperties.Kek): Map<String, SecretKeySpec> {
            val keys = LinkedHashMap<String, SecretKeySpec>()
            keys[reference(kek.currentId)] = spec(kek.currentKey, "currentKey")
            kek.retired.forEach { (id, value) ->
                keys[reference(id)] = spec(value, "retired.$id")
            }
            return keys
        }

        fun spec(
            value: String,
            field: String,
        ): SecretKeySpec {
            val decoded = decodeKeyEncryptionKey(value, field)
            return try {
                SecretKeySpec(decoded, KEY_ALGORITHM)
            } finally {
                decoded.fill(0)
            }
        }

        fun associatedData(
            organisationId: UUID,
            keyVersion: Int,
        ): ByteArray =
            "finaxis/tenant-dek/v1|$organisationId|$keyVersion".toByteArray(Charsets.UTF_8)
    }
}
