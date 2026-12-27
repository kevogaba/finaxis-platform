package com.finaxis.platform.common.documents.adapter.outbound.persistence

import com.finaxis.platform.common.documents.PurgeCandidate
import com.finaxis.platform.common.documents.StoredContent
import com.finaxis.platform.common.documents.StoredDocumentFacts
import com.finaxis.platform.common.documents.StoredObject
import com.finaxis.platform.common.documents.StoredObjectPurgeStore
import com.finaxis.platform.common.documents.StoredObjectStatus
import com.finaxis.platform.common.documents.StoredObjectStore
import com.finaxis.platform.jooq.tables.records.StoredObjectRecord
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/** jOOQ persistence of `stored_object` (`V78`). Every statement names the tenant. */
@Repository
class JooqStoredObjectStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : StoredObjectStore,
    StoredObjectPurgeStore {
    override fun insertPending(
        row: StoredObject,
        actorId: UUID,
    ) {
        val now = OffsetDateTime.now(clock)
        dsl
            .insertInto(STORED_OBJECT)
            .set(STORED_OBJECT.ID, row.id)
            .set(STORED_OBJECT.ORGANISATION_ID, row.organisationId)
            .set(STORED_OBJECT.STORAGE_KEY, row.storageKey)
            .set(STORED_OBJECT.CONTENT_TYPE, row.content.contentType)
            .set(STORED_OBJECT.SIZE_BYTES, row.content.sizeBytes)
            .set(STORED_OBJECT.SHA256, row.content.sha256)
            .set(STORED_OBJECT.OBJECT_KEY_ENC, row.objectKeyEnc)
            .set(STORED_OBJECT.ENCRYPTION_FORMAT, row.content.encryptionFormat)
            .set(STORED_OBJECT.STATUS, row.status.name)
            .set(STORED_OBJECT.CREATED_AT, now)
            .set(STORED_OBJECT.CREATED_BY, actorId)
            .set(STORED_OBJECT.UPDATED_AT, now)
            .set(STORED_OBJECT.UPDATED_BY, actorId)
            .execute()
    }

    override fun describe(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, StoredDocumentFacts> =
        dsl
            .select(STORED_OBJECT.ID, STORED_OBJECT.CONTENT_TYPE, STORED_OBJECT.SIZE_BYTES)
            .from(STORED_OBJECT)
            .where(STORED_OBJECT.ORGANISATION_ID.eq(organisationId))
            .and(STORED_OBJECT.ID.`in`(ids))
            .and(STORED_OBJECT.STATUS.eq(StoredObjectStatus.STORED.name))
            .fetch()
            .associate {
                checkNotNull(it.value1()) to
                    StoredDocumentFacts(checkNotNull(it.value2()), checkNotNull(it.value3()))
            }

    override fun markStored(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    ): Boolean =
        transition(
            row(organisationId, id).and(
                STORED_OBJECT.STATUS.eq(StoredObjectStatus.PENDING.name),
            ),
            StoredObjectStatus.STORED,
            null,
            actorId,
        ) == 1

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): StoredObject? =
        dsl
            .selectFrom(STORED_OBJECT)
            .where(row(organisationId, id))
            .fetchOne()
            ?.toStoredObject()

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): StoredObject? =
        dsl
            .selectFrom(STORED_OBJECT)
            .where(row(organisationId, id))
            .forUpdate()
            .fetchOne()
            ?.toStoredObject()

    override fun markPurging(
        organisationId: UUID,
        id: UUID,
        destroyedKey: String,
        actorId: UUID,
    ) {
        transition(row(organisationId, id), StoredObjectStatus.PURGING, destroyedKey, actorId)
    }

    override fun countPurgeable(cutoff: OffsetDateTime): Int =
        dsl.fetchCount(STORED_OBJECT, purgeableCondition(cutoff))

    override fun purgeable(
        cutoff: OffsetDateTime,
        limit: Int,
        offset: Int,
    ): List<PurgeCandidate> =
        dsl
            .select(STORED_OBJECT.ORGANISATION_ID, STORED_OBJECT.ID, STORED_OBJECT.STATUS)
            .from(STORED_OBJECT)
            .where(purgeableCondition(cutoff))
            .orderBy(STORED_OBJECT.UPDATED_AT, STORED_OBJECT.ID)
            .limit(limit)
            .offset(offset)
            .fetch {
                PurgeCandidate(
                    requireNotNull(it.value1()),
                    requireNotNull(it.value2()),
                    StoredObjectStatus.valueOf(requireNotNull(it.value3())),
                )
            }

    override fun lockPurgeable(
        organisationId: UUID,
        id: UUID,
        cutoff: OffsetDateTime,
    ): StoredObject? =
        dsl
            .selectFrom(STORED_OBJECT)
            .where(row(organisationId, id).and(purgeableCondition(cutoff)))
            .forUpdate()
            .skipLocked()
            .fetchOne()
            ?.toStoredObject()

    override fun markPurged(
        organisationId: UUID,
        id: UUID,
        destroyedKey: String?,
        actorId: UUID,
    ) {
        transition(row(organisationId, id), StoredObjectStatus.PURGED, destroyedKey, actorId)
    }

    private fun transition(
        condition: Condition,
        status: StoredObjectStatus,
        destroyedKey: String?,
        actorId: UUID,
    ): Int =
        dsl
            .update(STORED_OBJECT)
            .set(STORED_OBJECT.STATUS, status.name)
            .set(
                STORED_OBJECT.OBJECT_KEY_ENC,
                destroyedKey?.let { DSL.value(it) } ?: STORED_OBJECT.OBJECT_KEY_ENC,
            ).set(STORED_OBJECT.UPDATED_AT, OffsetDateTime.now(clock))
            .set(STORED_OBJECT.UPDATED_BY, actorId)
            .set(STORED_OBJECT.ROW_VERSION, STORED_OBJECT.ROW_VERSION.plus(1))
            .where(condition)
            .execute()

    private fun row(
        organisationId: UUID,
        id: UUID,
    ): Condition = STORED_OBJECT.ORGANISATION_ID.eq(organisationId).and(STORED_OBJECT.ID.eq(id))

    private fun purgeableCondition(cutoff: OffsetDateTime): Condition =
        STORED_OBJECT.STATUS.eq(StoredObjectStatus.PURGING.name).or(
            STORED_OBJECT.STATUS
                .eq(StoredObjectStatus.PENDING.name)
                .and(STORED_OBJECT.UPDATED_AT.lt(cutoff)),
        )

    private fun StoredObjectRecord.toStoredObject() =
        StoredObject(
            id = requireNotNull(id),
            organisationId = requireNotNull(organisationId),
            storageKey = requireNotNull(storageKey),
            content =
                StoredContent(
                    requireNotNull(contentType),
                    requireNotNull(sizeBytes),
                    requireNotNull(sha256),
                    requireNotNull(encryptionFormat),
                ),
            objectKeyEnc = requireNotNull(objectKeyEnc),
            status = StoredObjectStatus.valueOf(requireNotNull(status)),
        )
}
