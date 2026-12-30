package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_REVERSAL
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptReversal
import com.finaxis.platform.payments.application.receipt.ReceiptReversalStore
import com.finaxis.platform.payments.application.receipt.ReversalFilter
import com.finaxis.platform.payments.domain.ReceiptReversalOutcome
import com.finaxis.platform.payments.domain.ReceiptReversalStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `receipt_reversal` (`V117`); tenant-scoped throughout. */
@Component
class JooqReceiptReversalStore(
    private val dsl: DSLContext,
) : ReceiptReversalStore {
    override fun insert(
        receipt: Receipt,
        reason: String,
        actorId: UUID,
    ): ReceiptReversal {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(RECEIPT_REVERSAL)
            .set(RECEIPT_REVERSAL.ORGANISATION_ID, receipt.organisationId)
            .set(RECEIPT_REVERSAL.RECEIPT_ID, receipt.id)
            .set(RECEIPT_REVERSAL.REQUEST_REASON, reason)
            .set(RECEIPT_REVERSAL.STATUS, ReceiptReversalStatus.PENDING.name)
            .set(RECEIPT_REVERSAL.PROPOSED_BY, actorId)
            .set(RECEIPT_REVERSAL.PROPOSED_AT, now)
            .set(RECEIPT_REVERSAL.CREATED_AT, now)
            .set(RECEIPT_REVERSAL.CREATED_BY, actorId)
            .set(RECEIPT_REVERSAL.UPDATED_AT, now)
            .set(RECEIPT_REVERSAL.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toReversal()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): ReceiptReversal? {
        val query =
            dsl
                .selectFrom(RECEIPT_REVERSAL)
                .where(RECEIPT_REVERSAL.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT_REVERSAL.ID.eq(id))
        val row = if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne()
        return row?.toReversal()
    }

    override fun list(
        organisationId: UUID,
        filter: ReversalFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<ReceiptReversal> {
        val condition =
            listOfNotNull(
                RECEIPT_REVERSAL.ORGANISATION_ID.eq(organisationId),
                filter.status?.let { RECEIPT_REVERSAL.STATUS.eq(it.name) },
                filter.receiptId?.let { RECEIPT_REVERSAL.RECEIPT_ID.eq(it) },
                visibleBranchIds?.let { branches ->
                    ofReceipts(RECEIPT.BRANCH_ID.`in`(branches))
                },
            ).reduce(Condition::and)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(RECEIPT_REVERSAL)
                    .where(condition)
                    .orderBy(RECEIPT_REVERSAL.PROPOSED_AT.desc(), RECEIPT_REVERSAL.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toReversal() },
            totalItems = dsl.fetchCount(RECEIPT_REVERSAL, condition).toLong(),
        )
    }

    override fun decide(
        reversal: ReceiptReversal,
        to: ReceiptReversalStatus,
        outcome: ReceiptReversalOutcome?,
        reason: String?,
        actorId: UUID,
    ): ReceiptReversal {
        val rows =
            dsl
                .update(RECEIPT_REVERSAL)
                .set(RECEIPT_REVERSAL.STATUS, to.name)
                .set(RECEIPT_REVERSAL.OUTCOME, outcome?.name)
                .set(RECEIPT_REVERSAL.DECIDED_BY, actorId)
                .set(RECEIPT_REVERSAL.DECIDED_AT, DSL.currentOffsetDateTime())
                .set(RECEIPT_REVERSAL.DECISION_REASON, reason)
                .set(
                    RECEIPT_REVERSAL.SELF_APPROVED,
                    to == ReceiptReversalStatus.APPROVED && actorId == reversal.requestedBy,
                ).set(RECEIPT_REVERSAL.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(RECEIPT_REVERSAL.UPDATED_BY, actorId)
                .set(RECEIPT_REVERSAL.ROW_VERSION, RECEIPT_REVERSAL.ROW_VERSION.plus(1))
                .where(RECEIPT_REVERSAL.ORGANISATION_ID.eq(reversal.organisationId))
                .and(RECEIPT_REVERSAL.ID.eq(reversal.id))
                .and(RECEIPT_REVERSAL.STATUS.eq(ReceiptReversalStatus.PENDING.name))
                .execute()
        check(rows == 1) { "The locked request to undo a receipt was not written." }
        return checkNotNull(find(reversal.organisationId, reversal.id))
    }

    override fun isWaitingFor(receipt: Receipt): Boolean =
        waits(receipt.organisationId, RECEIPT_REVERSAL.RECEIPT_ID.eq(receipt.id))

    override fun isWaitingFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean = waits(organisationId, ofReceipts(RECEIPT.MEMBER_ID.eq(memberId)))

    private fun waits(
        organisationId: UUID,
        condition: Condition,
    ): Boolean =
        dsl.fetchExists(
            RECEIPT_REVERSAL,
            RECEIPT_REVERSAL.ORGANISATION_ID
                .eq(organisationId)
                .and(RECEIPT_REVERSAL.STATUS.eq(ReceiptReversalStatus.PENDING.name))
                .and(condition),
        )

    /** Requests on receipts for which [condition] holds. */
    private fun ofReceipts(condition: Condition): Condition =
        DSL.exists(
            DSL
                .selectOne()
                .from(RECEIPT)
                .where(RECEIPT.ORGANISATION_ID.eq(RECEIPT_REVERSAL.ORGANISATION_ID))
                .and(RECEIPT.ID.eq(RECEIPT_REVERSAL.RECEIPT_ID))
                .and(condition),
        )
}
