package com.finaxis.platform.common.datakeys

import java.util.UUID

/**
 * The key-encryption key port (#505, ADR 0060 D11): wraps a tenant's data key under the deployment
 * KEK and unwraps it again. The data key never leaves this port in the clear except to its caller,
 * and the wrap is bound to the tenant and the key version, so a wrapped key cannot be moved to
 * another tenant or version.
 *
 * The configured adapter
 * ([com.finaxis.platform.common.datakeys.adapter.outbound.kek.ConfiguredKeyEncryptionKeys]) is the
 * one shipped. A KMS-backed adapter implements this same port, with the same associated data, and
 * records its own reference (`kms:<key name>`) on each row it wraps.
 */
interface KeyEncryptionKeys {
    /** The reference of the KEK that new keys are wrapped under, as stored on a key row. */
    fun currentReference(): String

    /**
     * Wraps [dataKey] for the tenant's [keyVersion] under the current KEK.
     *
     * @throws IllegalArgumentException when [dataKey] is not exactly 32 bytes. The message names
     *   no byte.
     * @throws DataKeyWrapException when the KEK cannot seal the key. The message names no byte.
     */
    fun wrap(
        organisationId: UUID,
        keyVersion: Int,
        dataKey: ByteArray,
    ): WrappedDataKey

    /**
     * Unwraps [wrapped] for the tenant's [keyVersion], under the KEK its reference names.
     *
     * @throws KeyEncryptionKeyUnavailableException when no configured KEK has that reference.
     * @throws DataKeyUnwrapException when the bytes do not unwrap under this tenant and version.
     */
    fun unwrap(
        organisationId: UUID,
        keyVersion: Int,
        wrapped: WrappedDataKey,
    ): ByteArray
}

/**
 * A tenant data key as it is stored: the wrapped bytes and the reference of the KEK that wrapped
 * them. Holds key material, so its string form shows the reference and never the bytes.
 */
class WrappedDataKey(
    val wrappedKey: ByteArray,
    val kekReference: String,
) {
    /** Shows the reference only: the wrapped bytes are never part of a string representation. */
    override fun toString(): String =
        "WrappedDataKey(kekReference=$kekReference, wrappedKey=[redacted])"
}

/**
 * A wrapped key names a key-encryption key that is not configured here. Carries the reference
 * only.
 */
class KeyEncryptionKeyUnavailableException(
    kekReference: String,
) : RuntimeException("Key-encryption key $kekReference is not configured.")

/**
 * A wrapped tenant key did not unwrap under this tenant and version. Carries no cause, so no stack
 * trace can carry the bytes the failed authentication read.
 */
class DataKeyUnwrapException : RuntimeException("A tenant data key could not be unwrapped.")

/**
 * A tenant data key could not be sealed under the current KEK. Carries no cause: a cipher failure
 * is a property of the configured key, not of the data, and no stack trace is to carry key bytes.
 */
class DataKeyWrapException : RuntimeException("A tenant data key could not be wrapped.")
