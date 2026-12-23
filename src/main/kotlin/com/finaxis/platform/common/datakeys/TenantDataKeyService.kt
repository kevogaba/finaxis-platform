package com.finaxis.platform.common.datakeys

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.util.UUID

/**
 * The application service for tenant data keys (#505, ADR 0060 D11, W6): creates a tenant's first
 * version inside the approval transaction, rotates the active version, destroys a retired one,
 * re-wraps live keys under the current key-encryption key, and lists a tenant's versions.
 *
 * A new key is 32 bytes from one [SecureRandom], wrapped by the current KEK before it is stored,
 * and zeroed here whatever happens. Creating a key writes no audit row (decision E): the row's
 * `created_by` and `created_at` are its evidence. Rotation, destruction and the KEK re-wrap are
 * person acts (decision F): a system actor is refused, a reason is required, and each writes one
 * `HIGH` audit row of its ids, version numbers, counts and the operator's reason (see
 * [TenantDataKeyAuditActions]). No key material is ever written.
 *
 * A rotation and a destroy lock the tenant's version rows first (`FOR UPDATE`), so they serialise
 * per tenant. The KEK re-wrap differs: it locks only the batch of live rows it re-wraps, not a
 * tenant's rows, and it fails closed (see [rewrapUnderCurrentKek]). No key is cached (decision G):
 * each call unwraps what it needs and zeroes it.
 */
@Service
@Suppress("LongParameterList")
class TenantDataKeyService(
    private val store: TenantDataKeyStore,
    private val keks: KeyEncryptionKeys,
    private val properties: DataKeyProperties,
    private val auditService: AuditService,
    private val sources: List<TenantCiphertextSource>,
    private val meterRegistry: MeterRegistry,
    private val events: TransitionEventPublisher,
) : TenantDataKeyProvisioning {
    private val random = SecureRandom()

    /**
     * Creates version 1 for [organisationId] when it has no version 1 yet.
     *
     * @throws IllegalArgumentException for the reserved `PLATFORM` organisation, which holds no
     * data key.
     */
    @Transactional
    override fun createInitialKey(
        organisationId: UUID,
        actorId: UUID,
    ): Boolean {
        require(organisationId != PlatformOrganisation.ID) {
            "The PLATFORM organisation holds no tenant data key."
        }
        val dek = ByteArray(DEK_BYTES).also(random::nextBytes)
        try {
            val wrapped = keks.wrap(organisationId, INITIAL_VERSION, dek)
            val inserted =
                store.insertActive(
                    organisationId,
                    INITIAL_VERSION,
                    wrapped,
                    ALGORITHM,
                    actorId,
                )
            if (inserted) count(OPERATION_CREATE)
            return inserted
        } finally {
            dek.fill(0)
        }
    }

    /**
     * Rotates the tenant's active key: the active version is retired to `DECRYPT_ONLY` and a new
     * version, one above the highest the tenant holds, becomes `ACTIVE`, both in this transaction.
     * The retired version keeps decrypting what it encrypted until it is destroyed. The
     * re-key of the tenant's ciphertext is requested through the outbox in this transaction, so a
     * committed rotation always gets it and a rolled-back one requests nothing.
     *
     * The active version is read before the tenant's rows are locked, and the retirement is
     * conditional on it still being ACTIVE. So when two rotations of one tenant race, exactly one
     * succeeds; the other waits for the lock, finds its observed version retired, and answers
     * `data_keys.no_active_key` (a 409), leaving the tenant with one new version.
     *
     * @throws InvalidOperationException `data_keys.person_required` for a system actor, and
     *   `data_keys.reason_required` or `data_keys.reason_too_long` for a bad reason.
     * @throws ResourceNotFoundException for an unknown organisation.
     * @throws ConflictException `data_keys.tenant_not_eligible` for the `PLATFORM` organisation or
     *   a tenant that is not provisioning, active, suspended or deprovisioning, and
     *   `data_keys.no_active_key` for a tenant with no active version, or one a concurrent rotation
     *   has already retired.
     */
    @Transactional
    fun rotate(
        organisationId: UUID,
        actorId: UUID,
        reason: String,
    ): DataKeyRotation {
        requirePerson(actorId)
        requireReason(reason)
        requireEligible(organisationId)
        val observed = store.findActive(organisationId) ?: throw noActiveKey()
        val versions = store.lockAll(organisationId)
        val next = (versions.maxOfOrNull { it.metadata.keyVersion } ?: 0) + 1
        if (!store.retire(observed.metadata.id, actorId)) throw noActiveKey()
        val dek = ByteArray(DEK_BYTES).also(random::nextBytes)
        val newId =
            try {
                store.insertRotatedActive(
                    organisationId,
                    next,
                    keks.wrap(organisationId, next, dek),
                    ALGORITHM,
                    actorId,
                )
            } finally {
                dek.fill(0)
            }
        events.publish(TenantDataKeyRotated(organisationId, next))
        auditService.record(
            AuditCommand(
                actorType = ACTOR_TYPE_USER,
                actorId = actorId.toString(),
                tenantId = organisationId.toString(),
                action = TenantDataKeyAuditActions.ROTATE,
                resourceType = RESOURCE_TYPE,
                resourceId = newId.toString(),
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.HIGH,
                reason = reason,
                metadata =
                    mapOf(
                        "keyVersion" to next,
                        "previousKeyVersion" to observed.metadata.keyVersion,
                    ),
            ),
        )
        count(OPERATION_ROTATE)
        return DataKeyRotation(organisationId, next, observed.metadata.keyVersion)
    }

    /**
     * Destroys the retired version [keyVersion]: its wrapped key becomes NULL and the version is
     * kept as `DESTROYED`. Refused while any registered source still holds ciphertext under it, so
     * a destroy never strands data that a setting or a row still needs.
     *
     * @throws InvalidOperationException `data_keys.person_required` for a system actor.
     * @throws ResourceNotFoundException `data_keys.version_not_found` for a version the tenant
     *   does not hold.
     * @throws ConflictException `data_keys.version_not_retired` for a version that is not
     *   `DECRYPT_ONLY`, and `data_keys.ciphertext_remains` while ciphertext sits under it.
     */
    @Transactional
    fun destroy(
        organisationId: UUID,
        keyVersion: Int,
        actorId: UUID,
        reason: String,
    ) {
        requirePerson(actorId)
        requireReason(reason)
        val target = versionOf(organisationId, keyVersion)
        requireRetired(target)
        requireNoCiphertext(organisationId, keyVersion)
        store.destroy(target.metadata.id, actorId)
        auditService.record(
            AuditCommand(
                actorType = ACTOR_TYPE_USER,
                actorId = actorId.toString(),
                tenantId = organisationId.toString(),
                action = TenantDataKeyAuditActions.DESTROY,
                resourceType = RESOURCE_TYPE,
                resourceId = target.metadata.id.toString(),
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.HIGH,
                reason = reason,
                metadata = mapOf("keyVersion" to keyVersion),
            ),
        )
        count(OPERATION_DESTROY)
    }

    /**
     * Re-wraps one bounded batch of live keys that a retired KEK wrapped, under the current KEK.
     * Each key is unwrapped under the KEK its row names and wrapped again, so what it decrypts does
     * not change. The batch is at most `rewrap-batch-size` keys; the operator repeats the call
     * until [KekRewrapResult.remaining] is 0. A destroyed row is never touched.
     *
     * Fail-closed: if one row's KEK is missing from configuration, or its bytes do not unwrap, the
     * whole batch fails and its transaction rolls back, so no key is half re-wrapped. The operator
     * must restore that KEK to configuration before the call can succeed.
     *
     * @throws InvalidOperationException `data_keys.person_required` for a system actor, and
     *   `data_keys.reason_required` or `data_keys.reason_too_long` for a bad reason.
     * @throws KeyEncryptionKeyUnavailableException when a row names a KEK that is not configured.
     * @throws DataKeyUnwrapException when a row's bytes do not unwrap under its tenant and version.
     */
    @Transactional
    fun rewrapUnderCurrentKek(
        actorId: UUID,
        reason: String,
    ): KekRewrapResult {
        requirePerson(actorId)
        requireReason(reason)
        val current = keks.currentReference()
        val batch = store.lockStaleWrapped(current, properties.rewrapBatchSize)
        batch.forEach { rewrapOne(it, actorId) }
        val remaining = store.countStaleWrapped(current)
        auditService.record(
            AuditCommand(
                actorType = ACTOR_TYPE_USER,
                actorId = actorId.toString(),
                tenantId = PlatformOrganisation.ID.toString(),
                action = TenantDataKeyAuditActions.KEK_REWRAP,
                resourceType = RESOURCE_TYPE,
                resourceId = null,
                outcome = AuditOutcome.SUCCESS,
                severity = AuditSeverity.HIGH,
                reason = reason,
                metadata = mapOf("rewrapped" to batch.size, "remaining" to remaining),
            ),
        )
        meterRegistry
            .counter(OPERATIONS_METRIC, OPERATION_TAG, OPERATION_REWRAP)
            .increment(batch.size.toDouble())
        return KekRewrapResult(rewrapped = batch.size, remaining = remaining)
    }

    /**
     * One page of the tenant's key versions, newest first, each with the number of ciphertexts
     * that still sit under it. Carries no key material.
     *
     * @throws InvalidOperationException `data_keys.page_invalid` for a page below zero or a size
     *   outside 1 to 100.
     * @throws ResourceNotFoundException for an unknown organisation.
     */
    @Transactional(readOnly = true)
    fun list(
        organisationId: UUID,
        page: Int,
        size: Int,
    ): TenantDataKeyPage {
        if (page < 0 || size !in 1..MAX_PAGE_SIZE) {
            throw InvalidOperationException(
                PAGE_INVALID,
                "A page is zero or more, and a size is 1 to $MAX_PAGE_SIZE.",
            )
        }
        if (store.organisationStatus(organisationId) == null) throw ResourceNotFoundException()
        val counts = ciphertextCounts(organisationId)
        val items =
            store.list(organisationId, page.toLong() * size, size).map {
                TenantDataKeyView(it, counts[it.keyVersion] ?: 0L)
            }
        return TenantDataKeyPage(items, store.count(organisationId))
    }

    /** The number of ciphertexts the tenant holds under each key version, summed over sources. */
    fun ciphertextCounts(organisationId: UUID): Map<Int, Long> {
        val totals = mutableMapOf<Int, Long>()
        sources.forEach { source ->
            source.countByKeyVersion(organisationId).forEach { (version, count) ->
                totals.merge(version, count) { a, b -> a + b }
            }
        }
        return totals
    }

    /** Unwraps one live key and wraps it under the current KEK, zeroing the key in between. */
    private fun rewrapOne(
        stored: StoredTenantDataKey,
        actorId: UUID,
    ) {
        val metadata = stored.metadata
        val dek =
            keks.unwrap(
                metadata.organisationId,
                metadata.keyVersion,
                WrappedDataKey(checkNotNull(stored.wrappedKey), metadata.kekReference),
            )
        try {
            store.rewrap(
                metadata.id,
                keks.wrap(metadata.organisationId, metadata.keyVersion, dek),
                actorId,
            )
        } finally {
            dek.fill(0)
        }
    }

    /** Locks the tenant's versions and returns the one numbered [keyVersion]. */
    private fun versionOf(
        organisationId: UUID,
        keyVersion: Int,
    ): StoredTenantDataKey =
        store.lockAll(organisationId).firstOrNull { it.metadata.keyVersion == keyVersion }
            ?: throw ResourceNotFoundException(
                VERSION_NOT_FOUND,
                "The tenant has no such data key version.",
            )

    /** Only a retired version can be destroyed; the active one is never destroyed. */
    private fun requireRetired(stored: StoredTenantDataKey) {
        if (stored.metadata.status != TenantDataKeyStatus.DECRYPT_ONLY) {
            throw ConflictException(
                VERSION_NOT_RETIRED,
                "Only a retired data key version can be destroyed.",
            )
        }
    }

    /** Refuses while any registered source still holds ciphertext under [keyVersion]. */
    private fun requireNoCiphertext(
        organisationId: UUID,
        keyVersion: Int,
    ) {
        if ((ciphertextCounts(organisationId)[keyVersion] ?: 0L) > 0L) {
            throw ConflictException(
                CIPHERTEXT_REMAINS,
                "Data is still encrypted under this key version; let the re-key finish first.",
            )
        }
    }

    /** A system actor cannot perform a key operation: a person must (decision F). */
    private fun requirePerson(actorId: UUID) {
        if (SystemActor.isSystemActor(actorId)) {
            throw InvalidOperationException(
                PERSON_REQUIRED,
                "A person must perform this key operation.",
            )
        }
    }

    /**
     * A key operation is recorded with its reason: not blank, and at most 500 code points (a
     * supplementary character counts once, as a person reads it, not as two UTF-16 units).
     */
    private fun requireReason(reason: String) {
        if (reason.isBlank()) {
            throw InvalidOperationException(REASON_REQUIRED, "A key operation needs a reason.")
        }
        if (reason.codePointCount(0, reason.length) > MAX_REASON_CODE_POINTS) {
            throw InvalidOperationException(
                REASON_TOO_LONG,
                "A key operation's reason is at most $MAX_REASON_CODE_POINTS characters.",
            )
        }
    }

    private fun noActiveKey() =
        ConflictException(NO_ACTIVE_KEY, "The tenant has no active data key to rotate.")

    /** Refuses the `PLATFORM` organisation and a tenant whose status holds no live data. */
    private fun requireEligible(organisationId: UUID) {
        val status = store.organisationStatus(organisationId) ?: throw ResourceNotFoundException()
        if (organisationId == PlatformOrganisation.ID || status !in ELIGIBLE_STATUSES) {
            throw ConflictException(
                TENANT_NOT_ELIGIBLE,
                "The tenant's data keys cannot change in its current status.",
            )
        }
    }

    private fun count(operation: String) {
        meterRegistry.counter(OPERATIONS_METRIC, OPERATION_TAG, operation).increment()
    }

    internal companion object {
        const val ALGORITHM = "AES-256-GCM"
        const val INITIAL_VERSION = 1
        const val DEK_BYTES = 32
        const val OPERATIONS_METRIC = "finaxis.data_keys.operations"
        const val OPERATION_TAG = "operation"
        const val OPERATION_CREATE = "create"
        const val OPERATION_ROTATE = "rotate"
        const val OPERATION_DESTROY = "destroy"
        const val OPERATION_REWRAP = "rewrap"
        const val NO_ACTIVE_KEY = "data_keys.no_active_key"
        const val TENANT_NOT_ELIGIBLE = "data_keys.tenant_not_eligible"
        const val VERSION_NOT_FOUND = "data_keys.version_not_found"
        const val VERSION_NOT_RETIRED = "data_keys.version_not_retired"
        const val CIPHERTEXT_REMAINS = "data_keys.ciphertext_remains"
        const val PERSON_REQUIRED = "data_keys.person_required"
        const val REASON_REQUIRED = "data_keys.reason_required"
        const val REASON_TOO_LONG = "data_keys.reason_too_long"
        const val PAGE_INVALID = "data_keys.page_invalid"
        const val ACTOR_TYPE_USER = "USER"
        const val RESOURCE_TYPE = "TENANT_DATA_KEY"
        const val MAX_REASON_CODE_POINTS = 500
        const val MAX_PAGE_SIZE = 100

        /** The statuses whose tenant may hold, rotate and re-key data keys (decision J). */
        val ELIGIBLE_STATUSES = setOf("PROVISIONING", "ACTIVE", "SUSPENDED", "DEPROVISIONING")
    }
}
