package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.opening.NewOpeningBatch
import com.finaxis.platform.accounting.application.opening.OpeningBatchStore
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.jooq.tables.records.OpeningBalanceBatchRecord
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The jOOQ store of the opening-balance batch header (#520, ADR 0061 D4). Every statement is
 * tenant-scoped; [update] is a compare-and-set on `row_version`, and [lock] is `FOR UPDATE`.
 */
@Repository
class JooqOpeningBatchStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : OpeningBatchStore {
    override fun create(batch: NewOpeningBatch): OpeningBatch {
        val now = OffsetDateTime.now(clock)
        val record =
            dsl
                .insertInto(OPENING_BALANCE_BATCH)
                .set(OPENING_BALANCE_BATCH.ORGANISATION_ID, batch.organisationId)
                .set(OPENING_BALANCE_BATCH.OPENING_DATE, batch.openingDate)
                .set(OPENING_BALANCE_BATCH.DESCRIPTION, batch.description)
                .set(OPENING_BALANCE_BATCH.FUNCTIONAL_CURRENCY_CODE, batch.functionalCurrencyCode)
                .set(OPENING_BALANCE_BATCH.STATUS, OpeningBatchStatus.DRAFT.name)
                .set(OPENING_BALANCE_BATCH.CREATED_AT, now)
                .set(OPENING_BALANCE_BATCH.CREATED_BY, batch.createdBy)
                .set(OPENING_BALANCE_BATCH.UPDATED_AT, now)
                .set(OPENING_BALANCE_BATCH.UPDATED_BY, batch.createdBy)
                .returning()
                .fetchOne()
        return toBatch(requireNotNull(record) { "an insert returns its row" })
    }

    override fun find(
        organisationId: UUID,
        batchId: UUID,
    ): OpeningBatch? =
        dsl
            .selectFrom(OPENING_BALANCE_BATCH)
            .where(OPENING_BALANCE_BATCH.ORGANISATION_ID.eq(organisationId))
            .and(OPENING_BALANCE_BATCH.ID.eq(batchId))
            .fetchOne()
            ?.let(::toBatch)

    override fun lock(
        organisationId: UUID,
        batchId: UUID,
    ): OpeningBatch? =
        dsl
            .selectFrom(OPENING_BALANCE_BATCH)
            .where(OPENING_BALANCE_BATCH.ORGANISATION_ID.eq(organisationId))
            .and(OPENING_BALANCE_BATCH.ID.eq(batchId))
            .forUpdate()
            .fetchOne()
            ?.let(::toBatch)

    override fun list(
        organisationId: UUID,
        status: OpeningBatchStatus?,
        offset: Long,
        limit: Int,
    ): List<OpeningBatch> =
        dsl
            .selectFrom(OPENING_BALANCE_BATCH)
            .where(listCondition(organisationId, status))
            .orderBy(OPENING_BALANCE_BATCH.CREATED_AT.desc(), OPENING_BALANCE_BATCH.ID.desc())
            .offset(offset)
            .limit(limit)
            .fetch()
            .map(::toBatch)

    override fun count(
        organisationId: UUID,
        status: OpeningBatchStatus?,
    ): Long =
        dsl
            .selectCount()
            .from(OPENING_BALANCE_BATCH)
            .where(listCondition(organisationId, status))
            .fetchOne(0, Long::class.java)
            ?: 0L

    override fun update(
        batch: OpeningBatch,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(OPENING_BALANCE_BATCH)
            .set(OPENING_BALANCE_BATCH.OPENING_DATE, batch.openingDate)
            .set(OPENING_BALANCE_BATCH.DESCRIPTION, batch.description)
            .set(OPENING_BALANCE_BATCH.STATUS, batch.status.name)
            .set(OPENING_BALANCE_BATCH.STATUS_REASON, batch.statusReason)
            .set(OPENING_BALANCE_BATCH.SUBMITTED_BY, batch.submittedBy)
            .set(OPENING_BALANCE_BATCH.SUBMITTED_AT, batch.submittedAt?.offset())
            .set(OPENING_BALANCE_BATCH.DECIDED_BY, batch.decidedBy)
            .set(OPENING_BALANCE_BATCH.DECIDED_AT, batch.decidedAt?.offset())
            .set(OPENING_BALANCE_BATCH.POSTING_REQUEST_ID, batch.postingRequestId)
            .set(OPENING_BALANCE_BATCH.REVERSED_BY, batch.reversedBy)
            .set(OPENING_BALANCE_BATCH.REVERSED_AT, batch.reversedAt?.offset())
            .set(OPENING_BALANCE_BATCH.REVERSAL_POSTING_REQUEST_ID, batch.reversalPostingRequestId)
            .set(OPENING_BALANCE_BATCH.UPDATED_AT, OffsetDateTime.now(clock))
            .set(OPENING_BALANCE_BATCH.UPDATED_BY, actorId)
            .set(OPENING_BALANCE_BATCH.ROW_VERSION, OPENING_BALANCE_BATCH.ROW_VERSION.plus(1))
            .where(OPENING_BALANCE_BATCH.ORGANISATION_ID.eq(batch.organisationId))
            .and(OPENING_BALANCE_BATCH.ID.eq(batch.id))
            .and(OPENING_BALANCE_BATCH.ROW_VERSION.eq(batch.rowVersion))
            .execute() == 1

    private fun listCondition(
        organisationId: UUID,
        status: OpeningBatchStatus?,
    ) = OPENING_BALANCE_BATCH.ORGANISATION_ID.eq(organisationId).and(
        status?.let { OPENING_BALANCE_BATCH.STATUS.eq(it.name) } ?: DSL.noCondition(),
    )

    private fun toBatch(row: OpeningBalanceBatchRecord): OpeningBatch =
        OpeningBatch(
            id = row.id.requireValue(),
            organisationId = row.organisationId.requireValue(),
            openingDate = row.openingDate.requireValue(),
            description = row.description,
            functionalCurrencyCode = row.functionalCurrencyCode.requireValue().trim(),
            status = OpeningBatchStatus.valueOf(row.status.requireValue()),
            statusReason = row.statusReason,
            createdBy = row.createdBy.requireValue(),
            submittedBy = row.submittedBy,
            submittedAt = row.submittedAt?.toInstant(),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt?.toInstant(),
            postingRequestId = row.postingRequestId,
            reversedBy = row.reversedBy,
            reversedAt = row.reversedAt?.toInstant(),
            reversalPostingRequestId = row.reversalPostingRequestId,
            rowVersion = row.rowVersion.requireValue(),
        )

    private fun Instant.offset(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
}
