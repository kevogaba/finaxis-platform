package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.payments.PaymentDeadline
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.suspense.SuspenseFilter
import com.finaxis.platform.payments.application.suspense.SuspenseItem
import com.finaxis.platform.payments.application.suspense.SuspenseItemStore
import com.finaxis.platform.payments.domain.SuspenseStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `suspense_item` (`V119`); tenant-scoped throughout. */
@Component
class JooqSuspenseItemStore(
    private val dsl: DSLContext,
) : SuspenseItemStore {
    override fun open(
        receipt: Receipt,
        openedOn: LocalDate,
        deadline: PaymentDeadline,
        journalId: UUID,
        actorId: UUID,
    ): SuspenseItem {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(SUSPENSE_ITEM)
            .set(SUSPENSE_ITEM.ORGANISATION_ID, receipt.organisationId)
            .set(SUSPENSE_ITEM.RECEIPT_ID, receipt.id)
            .set(SUSPENSE_ITEM.BRANCH_ID, receipt.branchId)
            .set(SUSPENSE_ITEM.FORMER_MEMBER_ID, receipt.memberId)
            .set(SUSPENSE_ITEM.AMOUNT, receipt.amount)
            .set(SUSPENSE_ITEM.CURRENCY_CODE, receipt.currencyCode)
            .set(SUSPENSE_ITEM.STATUS, SuspenseStatus.OPEN.name)
            .set(SUSPENSE_ITEM.OPENED_ON, openedOn)
            .set(SUSPENSE_ITEM.RESOLVE_BY, deadline.resolveBy)
            .set(SUSPENSE_ITEM.ESCALATE_ON, deadline.escalateOn)
            .set(SUSPENSE_ITEM.OPENING_JOURNAL_ID, journalId)
            .set(SUSPENSE_ITEM.CREATED_AT, now)
            .set(SUSPENSE_ITEM.CREATED_BY, actorId)
            .set(SUSPENSE_ITEM.UPDATED_AT, now)
            .set(SUSPENSE_ITEM.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toItem()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): SuspenseItem? {
        val query =
            dsl
                .selectFrom(SUSPENSE_ITEM)
                .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(organisationId))
                .and(SUSPENSE_ITEM.ID.eq(id))
        val row = if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne()
        return row?.toItem()
    }

    override fun of(receipt: Receipt): List<SuspenseItem> =
        dsl
            .selectFrom(SUSPENSE_ITEM)
            .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(receipt.organisationId))
            .and(SUSPENSE_ITEM.RECEIPT_ID.eq(receipt.id))
            .orderBy(SUSPENSE_ITEM.CREATED_AT, SUSPENSE_ITEM.ID)
            .fetch { it.toItem() }

    override fun list(
        organisationId: UUID,
        filter: SuspenseFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<SuspenseItem> {
        val condition =
            listOfNotNull(
                SUSPENSE_ITEM.ORGANISATION_ID.eq(organisationId),
                visibleBranchIds?.let { SUSPENSE_ITEM.BRANCH_ID.`in`(it) },
                filter.status?.let { SUSPENSE_ITEM.STATUS.eq(it.name) },
                filter.branchId?.let { SUSPENSE_ITEM.BRANCH_ID.eq(it) },
                filter.escalated?.let {
                    SUSPENSE_ITEM.ESCALATED_ON.run { if (it) isNotNull else isNull }
                },
                filter.overdueOn?.let {
                    SUSPENSE_ITEM.STATUS
                        .eq(SuspenseStatus.OPEN.name)
                        .and(SUSPENSE_ITEM.RESOLVE_BY.lt(it))
                },
            ).reduce(Condition::and)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(SUSPENSE_ITEM)
                    .where(condition)
                    .orderBy(SUSPENSE_ITEM.OPENED_ON, SUSPENSE_ITEM.ID)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toItem() },
            totalItems = dsl.fetchCount(SUSPENSE_ITEM, condition).toLong(),
        )
    }

    override fun close(
        item: SuspenseItem,
        to: SuspenseStatus,
        closedOn: LocalDate,
        journalId: UUID,
        actorId: UUID,
    ): SuspenseItem {
        val row =
            dsl
                .update(SUSPENSE_ITEM)
                .set(SUSPENSE_ITEM.STATUS, to.name)
                .set(SUSPENSE_ITEM.CLOSED_ON, closedOn)
                .set(SUSPENSE_ITEM.RELEASE_JOURNAL_ID, journalId)
                .set(SUSPENSE_ITEM.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(SUSPENSE_ITEM.UPDATED_BY, actorId)
                .set(SUSPENSE_ITEM.ROW_VERSION, SUSPENSE_ITEM.ROW_VERSION.plus(1))
                .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(item.organisationId))
                .and(SUSPENSE_ITEM.ID.eq(item.id))
                .and(SUSPENSE_ITEM.STATUS.eq(SuspenseStatus.OPEN.name))
                .returning()
                .fetchOne()
        return checkNotNull(row) { "The locked item in suspense was not written." }.toItem()
    }

    /** The system marks it, so nobody is named as having updated the row. */
    override fun escalate(
        organisationId: UUID,
        today: LocalDate,
    ): Int =
        dsl
            .update(SUSPENSE_ITEM)
            .set(SUSPENSE_ITEM.ESCALATED_ON, today)
            .set(SUSPENSE_ITEM.UPDATED_AT, DSL.currentOffsetDateTime())
            .setNull(SUSPENSE_ITEM.UPDATED_BY)
            .set(SUSPENSE_ITEM.ROW_VERSION, SUSPENSE_ITEM.ROW_VERSION.plus(1))
            .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(organisationId))
            .and(SUSPENSE_ITEM.STATUS.eq(SuspenseStatus.OPEN.name))
            .and(SUSPENSE_ITEM.ESCALATED_ON.isNull)
            .and(SUSPENSE_ITEM.ESCALATE_ON.lt(today))
            .execute()
}
