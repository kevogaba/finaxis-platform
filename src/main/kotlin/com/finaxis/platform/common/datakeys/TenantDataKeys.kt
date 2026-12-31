package com.finaxis.platform.common.datakeys

import com.finaxis.platform.common.transitions.OutboxEvent
import java.time.OffsetDateTime
import java.util.UUID

/** Where a tenant data key is in its life (ADR 0060 D11, Q9, `chk_tenant_data_key_status`). */
enum class TenantDataKeyStatus {
    /** The version new ciphertext is written under. At most one per tenant. */
    ACTIVE,

    /** A retired version that still decrypts what it encrypted, until nothing remains under it. */
    DECRYPT_ONLY,

    /** A version whose material is gone, kept as evidence that ciphertext under it is lost. */
    DESTROYED,
}

/** The metadata of one tenant data key version, without its key material. */
data class TenantDataKeyMetadata(
    val id: UUID,
    val organisationId: UUID,
    val keyVersion: Int,
    val status: TenantDataKeyStatus,
    val algorithm: String,
    val kekReference: String,
    val activatedAt: OffsetDateTime,
    val retiredAt: OffsetDateTime?,
    val destroyedAt: OffsetDateTime?,
)

/**
 * A stored tenant data key: its metadata and the bytes the KEK wrapped it to. [wrappedKey] is
 * `null` exactly when the version is destroyed. Holds key material, so its string form shows the
 * metadata and never the wrapped bytes.
 */
class StoredTenantDataKey(
    val metadata: TenantDataKeyMetadata,
    val wrappedKey: ByteArray?,
) {
    /** Shows the metadata; the wrapped bytes are redacted. */
    override fun toString(): String =
        "StoredTenantDataKey(metadata=$metadata, wrappedKey=[redacted])"
}

/**
 * The persistence port for tenant data keys (#505). Reads return key rows as stored; a write is a
 * conditional statement the store owns, so the service never composes SQL. It has one method per
 * query of the one table, so splitting it is a separate design change.
 */
@Suppress("TooManyFunctions")
interface TenantDataKeyStore {
    /** The tenant's [TenantDataKeyStatus.ACTIVE] version, or `null` when it has none. */
    fun findActive(organisationId: UUID): StoredTenantDataKey?

    /**
     * The tenant's [TenantDataKeyStatus.ACTIVE] version, locked `FOR SHARE` until the caller's
     * transaction ends. A write that encrypts under the active version takes this read, so a
     * rotation (which takes `FOR UPDATE` on every version) waits for the write to commit: no
     * ciphertext can appear under a version after its rotation commits.
     */
    fun findActiveForShare(organisationId: UUID): StoredTenantDataKey?

    /** The tenant's version [keyVersion], whatever its status, or `null` when it does not exist. */
    fun find(
        organisationId: UUID,
        keyVersion: Int,
    ): StoredTenantDataKey?

    /**
     * Inserts an `ACTIVE` version. Returns `true` when a row was inserted and `false` when any
     * unique index refuses it: the version already exists, or a racing creator holds the tenant's
     * active key (`ON CONFLICT DO NOTHING` without a target). Creation only: a rotation must retire
     * the active version first and does not use this insert.
     */
    fun insertActive(
        organisationId: UUID,
        keyVersion: Int,
        wrapped: WrappedDataKey,
        algorithm: String,
        actorId: UUID,
    ): Boolean

    /** The status of the organisation, as stored, or `null` when no such organisation exists. */
    fun organisationStatus(organisationId: UUID): String?

    /**
     * Locks every version of the tenant (`FOR UPDATE`, ordered by version) and returns them. A
     * rotation, a destroy and a re-key take this lock first, so they serialise per tenant.
     */
    fun lockAll(organisationId: UUID): List<StoredTenantDataKey>

    /**
     * Inserts the ACTIVE version of a rotation and returns its id. Unlike [insertActive] it has no
     * conflict target: a row the database refuses fails the caller's transaction, it is never
     * skipped. The rotation retires the previous active version first.
     */
    fun insertRotatedActive(
        organisationId: UUID,
        keyVersion: Int,
        wrapped: WrappedDataKey,
        algorithm: String,
        actorId: UUID,
    ): UUID

    /**
     * Moves the ACTIVE version [id] to DECRYPT_ONLY and stamps its retirement. Returns `false`
     * when [id] is no longer ACTIVE, which is how a concurrent rotation that already retired it
     * is seen.
     */
    fun retire(
        id: UUID,
        actorId: UUID,
    ): Boolean

    /** Destroys the DECRYPT_ONLY version [id]: its wrapped key becomes NULL and it is stamped. */
    fun destroy(
        id: UUID,
        actorId: UUID,
    )

    /** Replaces the wrapped key of the live version [id] and the reference of its KEK. */
    fun rewrap(
        id: UUID,
        wrapped: WrappedDataKey,
        actorId: UUID,
    )

    /**
     * Locks up to [limit] live versions (not DESTROYED) whose KEK reference is not
     * [currentKekReference], ordered by id.
     */
    fun lockStaleWrapped(
        currentKekReference: String,
        limit: Int,
    ): List<StoredTenantDataKey>

    /** The number of live versions wrapped under a KEK other than [currentKekReference]. */
    fun countStaleWrapped(currentKekReference: String): Long

    /** One page of a tenant's version metadata, newest version first. */
    fun list(
        organisationId: UUID,
        offset: Long,
        limit: Int,
    ): List<TenantDataKeyMetadata>

    /** The number of versions the tenant holds. */
    fun count(organisationId: UUID): Long

    /** The number of eligible tenants (decision J, not `PLATFORM`) that hold no version at all. */
    fun countOrganisationsAwaitingKey(): Int

    /**
     * Up to [limit] eligible tenants that hold no version at all, by id, from [offset] of that
     * order. The maintenance job gives each its first version.
     */
    fun organisationsAwaitingKey(
        limit: Int,
        offset: Int,
    ): List<UUID>

    /** The number of tenants that hold a `DECRYPT_ONLY` version. */
    fun countOrganisationsWithRetiredKeys(): Int

    /**
     * Up to [limit] tenants that hold a `DECRYPT_ONLY` version, by id, from [offset] of that order.
     * The maintenance job checks each for ciphertext still under a retired version.
     */
    fun organisationsWithRetiredKeys(
        limit: Int,
        offset: Int,
    ): List<UUID>
}

/**
 * Encrypts and decrypts tenant values under the tenant's data key (#505, ADR 0060 D11). A caller
 * names the tenant and a context (a stable label of what is encrypted, such as
 * `lifecycle:setting`). The context is bound into the ciphertext, so an envelope moved to another
 * context does not open. Every operation runs only inside the tenant's own [TenantDataScope] or
 * request context.
 *
 * Failures: [TenantDataKeyMissingException] when the tenant or version does not exist,
 * [TenantDataKeyDestroyedException] for a destroyed version, [TenantDataDecryptionException] when
 * an envelope does not authenticate, and [MalformedTenantCiphertextException] for text that is not
 * an envelope. The KEK port may also throw [KeyEncryptionKeyUnavailableException] (a wrapped key
 * names a KEK that is not configured) or [DataKeyUnwrapException] (the wrapped key does not unwrap
 * under this tenant and version). Neither carries key material, and neither is wrapped here.
 *
 * **Who may call it.** Only this package, the two stores that keep sensitive tenant settings
 * (`JooqOrganisationSettingsStore` seals and opens each row's value,
 * `OrganisationSettingCiphertextSource` re-seals envelopes on a key rotation), the two that keep
 * a member's date of birth (`JooqMemberStore` and `MemberPersonCiphertextSource`), the source of
 * identifier values (`MemberIdentifierCiphertextSource`), the two that keep payroll numbers
 * (`JooqMemberEmploymentStore` and `MemberEmploymentCiphertextSource`), the two that keep a
 * member change's values (`JooqMemberRevisionStore` and `MemberRevisionCiphertextSource`), the two
 * that keep the society's own account numbers (`JooqSettlementAccountStore` and
 * `SettlementAccountCiphertextSource`), the two that keep a statement line's text
 * (`JooqStatementStore` and `StatementLineCiphertextSource`), the three that keep where a member is
 * paid (`PayoutBeneficiaryCipher`, `MemberPayoutAccountCiphertextSource` and
 * `PayoutCiphertextSource`), the three that keep a loan applicant's finances
 * (`JooqLoanApplicationStore`, `JooqLoanApplicationPersonalData` and
 * `LoanApplicationCiphertextSource`) and the document store's classes. That
 * list is the real call graph, not a wildcard, and `TenantDataCipherCallerRuleTests`
 * refuses any other class that names this interface or calls the [encryptText] and [decryptText]
 * extensions. A new envelope store is added to that test's allow-list in the same change, with the
 * reason, and registers as a `TenantCiphertextSource` (see `docs/operations/tenant-data-keys.md`).
 */
interface TenantDataCipher {
    /** Encrypts [plaintext] under the tenant's active version and returns the envelope. */
    fun encrypt(
        organisationId: UUID,
        context: String,
        plaintext: ByteArray,
    ): String

    /** Decrypts an [envelope] of this tenant in [context]. The caller zeroes the result. */
    fun decrypt(
        organisationId: UUID,
        context: String,
        envelope: String,
    ): ByteArray

    /**
     * Returns [envelope] unchanged when it is under the active version, else decrypts and
     * re-encrypts it. An envelope already under the active version is checked for shape only and
     * returned without being opened, so its authentication is verified when it is decrypted, not
     * here.
     */
    fun reencrypt(
        organisationId: UUID,
        context: String,
        envelope: String,
    ): String
}

/** Encrypts the UTF-8 bytes of [text]. */
fun TenantDataCipher.encryptText(
    organisationId: UUID,
    context: String,
    text: String,
): String = encrypt(organisationId, context, text.toByteArray(Charsets.UTF_8))

/** Decrypts [envelope] to a UTF-8 string, zeroing the plaintext bytes after the conversion. */
fun TenantDataCipher.decryptText(
    organisationId: UUID,
    context: String,
    envelope: String,
): String {
    val bytes = decrypt(organisationId, context, envelope)
    return try {
        String(bytes, Charsets.UTF_8)
    } finally {
        bytes.fill(0)
    }
}

/** One version of a tenant's keys with the number of ciphertexts that still sit under it. */
data class TenantDataKeyView(
    val metadata: TenantDataKeyMetadata,
    val ciphertextCount: Long,
)

/** One page of a tenant's key versions and the total number of versions. */
data class TenantDataKeyPage(
    val items: List<TenantDataKeyView>,
    val totalItems: Long,
)

/** The outcome of a rotation: the new active [keyVersion] and the one it retired. */
data class DataKeyRotation(
    val organisationId: UUID,
    val keyVersion: Int,
    val previousKeyVersion: Int,
)

/** One KEK re-wrap batch: keys re-wrapped now, and live keys still on a retired KEK. */
data class KekRewrapResult(
    val rewrapped: Int,
    val remaining: Long,
)

/** Creates a tenant's first data key, inside the approval transaction (ADR 0060 W6). */
fun interface TenantDataKeyProvisioning {
    /** Returns `true` when a version 1 was created and `false` when the tenant already had one. */
    fun createInitialKey(
        organisationId: UUID,
        actorId: UUID,
    ): Boolean
}

/**
 * A store that keeps [TenantDataCipher] envelopes registers one bean of this type (#505, ADR 0060
 * D11). A destroy of a version is refused while any registered source still holds ciphertext under
 * it, so a store that is not registered can strand its data.
 */
interface TenantCiphertextSource {
    /** A stable name for the source, used as a telemetry tag and in messages. */
    val sourceName: String

    /** The number of ciphertexts the tenant holds under each key version. */
    fun countByKeyVersion(organisationId: UUID): Map<Int, Long>

    /**
     * Re-encrypts up to [limit] of the tenant's ciphertexts that are not under [targetKeyVersion].
     * Joins the caller's transaction and returns how many it moved. The caller runs it in the
     * tenant's own [TenantDataScope] and pins [targetKeyVersion] to the version it holds `FOR
     * SHARE` in that transaction. An envelope already under [targetKeyVersion] is skipped without
     * being opened, so its integrity is verified when it is decrypted, not at re-encryption.
     */
    fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int
}

/**
 * A tenant's active data key is now [keyVersion], and its ciphertext is to be moved to it (#505,
 * ADR 0060 W6 step 5).
 */
data class TenantDataKeyRotated(
    val organisationId: UUID,
    val keyVersion: Int,
) : OutboxEvent

/** A failure of the tenant data cipher. Its message names an organisation or a version at most. */
open class TenantDataCipherException(
    message: String,
) : RuntimeException(message)

/** The operation runs outside the tenant's own scope or request context. */
class TenantDataContextException(
    message: String,
) : TenantDataCipherException(message)

/** The tenant has no key, or the envelope names a version that does not exist. */
class TenantDataKeyMissingException(
    message: String,
) : TenantDataCipherException(message)

/** The envelope's version has been destroyed, so its ciphertext can no longer be read. */
class TenantDataKeyDestroyedException(
    message: String,
) : TenantDataCipherException(message)

/** The envelope did not authenticate under this tenant, context and version. */
class TenantDataDecryptionException(
    message: String,
) : TenantDataCipherException(message)

/** The text is not an envelope this codec produced. */
class MalformedTenantCiphertextException(
    message: String,
) : TenantDataCipherException(message)
