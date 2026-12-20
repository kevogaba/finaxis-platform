package com.finaxis.platform.common.datakeys.adapter.outbound.persistence

import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.datakeys.StoredTenantDataKey
import com.finaxis.platform.common.datakeys.TenantDataKeyMetadata
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataKeyStatus
import com.finaxis.platform.common.datakeys.TenantDataKeyStore
import com.finaxis.platform.common.datakeys.WrappedDataKey
import com.finaxis.platform.jooq.tables.records.TenantDataKeyRecord
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import org.jooq.DSLContext
import org.jooq.InsertSetMoreStep
import org.jooq.Record
import org.jooq.impl.DSL.selectOne
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `tenant_data_key` adapter behind [TenantDataKeyStore] (#505, `V61`), on the jOOQ DSL only.
 *
 * Every timestamp comes from the injected [Clock]. An insert takes its id and guid from the
 * database defaults and never writes `destroyed_at` or `retired_at`. The application role may
 * insert and read the table and update only its decision and destruction columns, so a version is
 * never deleted and a destroyed one stays as evidence. Every update stamps `updated_at`,
 * `updated_by` and advances `row_version`.
 */
@Suppress("TooManyFunctions") // One method per query of the port, as TenantDataKeyStore is.
@Component
class JooqTenantDataKeyStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : TenantDataKeyStore {
    override fun findActive(organisationId: UUID): StoredTenantDataKey? =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId))
            .and(TENANT_DATA_KEY.STATUS.eq(TenantDataKeyStatus.ACTIVE.name))
            .fetchOne()
            ?.let(::toStored)

    override fun find(
        organisationId: UUID,
        keyVersion: Int,
    ): StoredTenantDataKey? =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId))
            .and(TENANT_DATA_KEY.KEY_VERSION.eq(keyVersion))
            .fetchOne()
            ?.let(::toStored)

    override fun findActiveForShare(organisationId: UUID): StoredTenantDataKey? =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId))
            .and(TENANT_DATA_KEY.STATUS.eq(TenantDataKeyStatus.ACTIVE.name))
            .forShare()
            .fetchOne()
            ?.let(::toStored)

    override fun insertActive(
        organisationId: UUID,
        keyVersion: Int,
        wrapped: WrappedDataKey,
        algorithm: String,
        actorId: UUID,
    ): Boolean {
        val inserted =
            insertRow(organisationId, keyVersion, wrapped, algorithm, actorId)
                // Untargeted on purpose: every unique index is an arbiter, so a racing creator
                // that loses on uq_tenant_data_key_active also returns false, not 23505.
                .onConflictDoNothing()
                .execute()
        return inserted == 1
    }

    override fun insertRotatedActive(
        organisationId: UUID,
        keyVersion: Int,
        wrapped: WrappedDataKey,
        algorithm: String,
        actorId: UUID,
    ): UUID =
        insertRow(organisationId, keyVersion, wrapped, algorithm, actorId)
            .returning(TENANT_DATA_KEY.ID)
            .fetchOne()
            ?.id
            ?: error("The rotated data key version was not inserted.")

    override fun organisationStatus(organisationId: UUID): String? =
        dsl
            .select(ORGANISATION.STATUS)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne(ORGANISATION.STATUS)

    override fun lockAll(organisationId: UUID): List<StoredTenantDataKey> =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId))
            .orderBy(TENANT_DATA_KEY.KEY_VERSION)
            .forUpdate()
            .fetch(::toStored)

    override fun retire(
        id: UUID,
        actorId: UUID,
    ): Boolean {
        val now = OffsetDateTime.now(clock)
        val updated =
            dsl
                .update(TENANT_DATA_KEY)
                .set(TENANT_DATA_KEY.STATUS, TenantDataKeyStatus.DECRYPT_ONLY.name)
                .set(TENANT_DATA_KEY.RETIRED_AT, now)
                .set(TENANT_DATA_KEY.UPDATED_AT, now)
                .set(TENANT_DATA_KEY.UPDATED_BY, actorId)
                .set(TENANT_DATA_KEY.ROW_VERSION, TENANT_DATA_KEY.ROW_VERSION.plus(1L))
                .where(TENANT_DATA_KEY.ID.eq(id))
                .and(TENANT_DATA_KEY.STATUS.eq(TenantDataKeyStatus.ACTIVE.name))
                .execute()
        return updated == 1
    }

    override fun destroy(
        id: UUID,
        actorId: UUID,
    ) {
        val now = OffsetDateTime.now(clock)
        val updated =
            dsl
                .update(TENANT_DATA_KEY)
                .set(TENANT_DATA_KEY.STATUS, TenantDataKeyStatus.DESTROYED.name)
                .set(TENANT_DATA_KEY.WRAPPED_KEY, null as ByteArray?)
                .set(TENANT_DATA_KEY.DESTROYED_AT, now)
                .set(TENANT_DATA_KEY.UPDATED_AT, now)
                .set(TENANT_DATA_KEY.UPDATED_BY, actorId)
                .set(TENANT_DATA_KEY.ROW_VERSION, TENANT_DATA_KEY.ROW_VERSION.plus(1L))
                .where(TENANT_DATA_KEY.ID.eq(id))
                .and(TENANT_DATA_KEY.STATUS.eq(TenantDataKeyStatus.DECRYPT_ONLY.name))
                .execute()
        check(updated == 1) { "A data key version was not destroyed: it is not DECRYPT_ONLY." }
    }

    override fun rewrap(
        id: UUID,
        wrapped: WrappedDataKey,
        actorId: UUID,
    ) {
        val now = OffsetDateTime.now(clock)
        val updated =
            dsl
                .update(TENANT_DATA_KEY)
                .set(TENANT_DATA_KEY.WRAPPED_KEY, wrapped.wrappedKey)
                .set(TENANT_DATA_KEY.KEK_REFERENCE, wrapped.kekReference)
                .set(TENANT_DATA_KEY.UPDATED_AT, now)
                .set(TENANT_DATA_KEY.UPDATED_BY, actorId)
                .set(TENANT_DATA_KEY.ROW_VERSION, TENANT_DATA_KEY.ROW_VERSION.plus(1L))
                .where(TENANT_DATA_KEY.ID.eq(id))
                .and(TENANT_DATA_KEY.STATUS.ne(TenantDataKeyStatus.DESTROYED.name))
                .execute()
        check(updated == 1) { "A data key version was not re-wrapped: it is destroyed." }
    }

    override fun lockStaleWrapped(
        currentKekReference: String,
        limit: Int,
    ): List<StoredTenantDataKey> =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.STATUS.ne(TenantDataKeyStatus.DESTROYED.name))
            .and(TENANT_DATA_KEY.KEK_REFERENCE.ne(currentKekReference))
            .orderBy(TENANT_DATA_KEY.ID)
            .limit(limit)
            .forUpdate()
            .fetch(::toStored)

    override fun countStaleWrapped(currentKekReference: String): Long =
        dsl
            .fetchCount(
                TENANT_DATA_KEY,
                TENANT_DATA_KEY.STATUS
                    .ne(TenantDataKeyStatus.DESTROYED.name)
                    .and(TENANT_DATA_KEY.KEK_REFERENCE.ne(currentKekReference)),
            ).toLong()

    override fun list(
        organisationId: UUID,
        offset: Long,
        limit: Int,
    ): List<TenantDataKeyMetadata> =
        // Only the metadata columns: a listing never reads the wrapped key bytes.
        dsl
            .select(METADATA_FIELDS)
            .from(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId))
            .orderBy(TENANT_DATA_KEY.KEY_VERSION.desc())
            .limit(limit)
            .offset(offset)
            .fetch { metadataOf(it) }

    override fun count(organisationId: UUID): Long =
        dsl.fetchCount(TENANT_DATA_KEY, TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId)).toLong()

    override fun countOrganisationsAwaitingKey(): Int = dsl.fetchCount(awaitingKey())

    override fun organisationsAwaitingKey(
        limit: Int,
        offset: Int,
    ): List<UUID> =
        awaitingKey()
            .orderBy(ORGANISATION.ID)
            .limit(limit)
            .offset(offset)
            .fetch(ORGANISATION.ID)
            .filterNotNull()

    override fun countOrganisationsWithRetiredKeys(): Int = dsl.fetchCount(retiredKeyTenants())

    override fun organisationsWithRetiredKeys(
        limit: Int,
        offset: Int,
    ): List<UUID> =
        retiredKeyTenants()
            .orderBy(TENANT_DATA_KEY.ORGANISATION_ID)
            .limit(limit)
            .offset(offset)
            .fetch(TENANT_DATA_KEY.ORGANISATION_ID)
            .filterNotNull()

    /**
     * The eligible tenants with no version at all. Ordered by id by the caller, so a window of it
     * is stable from one run to the next.
     */
    private fun awaitingKey() =
        dsl
            .select(ORGANISATION.ID)
            .from(ORGANISATION)
            .where(ORGANISATION.STATUS.`in`(TenantDataKeyService.ELIGIBLE_STATUSES))
            .and(ORGANISATION.ID.ne(PlatformOrganisation.ID))
            .andNotExists(
                selectOne()
                    .from(TENANT_DATA_KEY)
                    .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(ORGANISATION.ID)),
            )

    /**
     * The tenants with a `DECRYPT_ONLY` version, one row each. Ordered by id by the caller, so the
     * maintenance job's rotation over them is stable (see [TenantDataKeyStore]).
     */
    private fun retiredKeyTenants() =
        dsl
            .select(TENANT_DATA_KEY.ORGANISATION_ID)
            .from(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.STATUS.eq(TenantDataKeyStatus.DECRYPT_ONLY.name))
            .groupBy(TENANT_DATA_KEY.ORGANISATION_ID)

    /** The insert creation and rotation share; the caller chooses the conflict rule. */
    private fun insertRow(
        organisationId: UUID,
        keyVersion: Int,
        wrapped: WrappedDataKey,
        algorithm: String,
        actorId: UUID,
    ): InsertSetMoreStep<TenantDataKeyRecord> {
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(TENANT_DATA_KEY)
            .set(TENANT_DATA_KEY.ORGANISATION_ID, organisationId)
            .set(TENANT_DATA_KEY.KEY_VERSION, keyVersion)
            .set(TENANT_DATA_KEY.WRAPPED_KEY, wrapped.wrappedKey)
            .set(TENANT_DATA_KEY.KEK_REFERENCE, wrapped.kekReference)
            .set(TENANT_DATA_KEY.ALGORITHM, algorithm)
            .set(TENANT_DATA_KEY.STATUS, TenantDataKeyStatus.ACTIVE.name)
            .set(TENANT_DATA_KEY.ACTIVATED_AT, now)
            .set(TENANT_DATA_KEY.CREATED_AT, now)
            .set(TENANT_DATA_KEY.CREATED_BY, actorId)
            .set(TENANT_DATA_KEY.UPDATED_AT, now)
            .set(TENANT_DATA_KEY.UPDATED_BY, actorId)
    }

    private fun toStored(row: TenantDataKeyRecord) =
        StoredTenantDataKey(
            metadata = metadataOf(row),
            wrappedKey = row.wrappedKey,
        )

    private fun metadataOf(row: Record) =
        TenantDataKeyMetadata(
            id = checkNotNull(row[TENANT_DATA_KEY.ID]),
            organisationId = checkNotNull(row[TENANT_DATA_KEY.ORGANISATION_ID]),
            keyVersion = checkNotNull(row[TENANT_DATA_KEY.KEY_VERSION]),
            status = TenantDataKeyStatus.valueOf(checkNotNull(row[TENANT_DATA_KEY.STATUS])),
            algorithm = checkNotNull(row[TENANT_DATA_KEY.ALGORITHM]),
            kekReference = checkNotNull(row[TENANT_DATA_KEY.KEK_REFERENCE]),
            activatedAt = checkNotNull(row[TENANT_DATA_KEY.ACTIVATED_AT]),
            retiredAt = row[TENANT_DATA_KEY.RETIRED_AT],
            destroyedAt = row[TENANT_DATA_KEY.DESTROYED_AT],
        )

    private companion object {
        /** The columns of [TenantDataKeyMetadata]: every column except the wrapped key. */
        val METADATA_FIELDS =
            listOf(
                TENANT_DATA_KEY.ID,
                TENANT_DATA_KEY.ORGANISATION_ID,
                TENANT_DATA_KEY.KEY_VERSION,
                TENANT_DATA_KEY.STATUS,
                TENANT_DATA_KEY.ALGORITHM,
                TENANT_DATA_KEY.KEK_REFERENCE,
                TENANT_DATA_KEY.ACTIVATED_AT,
                TENANT_DATA_KEY.RETIRED_AT,
                TENANT_DATA_KEY.DESTROYED_AT,
            )
    }
}
