package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.till.CashTransfer
import com.finaxis.platform.payments.application.till.CashTransferCancellation
import com.finaxis.platform.payments.application.till.CashTransferDecision
import com.finaxis.platform.payments.application.till.CashTransferReceipt
import com.finaxis.platform.payments.application.till.CashTransferStore
import com.finaxis.platform.payments.application.till.NewCashTransfer
import com.finaxis.platform.payments.domain.CashTransferStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `cash_transfer` (`V114`), read with the till the cash leaves; tenant-scoped throughout. */
@Component
class JooqCashTransferStore(
    private val dsl: DSLContext,
) : CashTransferStore {
    override fun insert(
        organisationId: UUID,
        transfer: NewCashTransfer,
        actorId: UUID,
    ): CashTransfer {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(CASH_TRANSFER)
                .set(CASH_TRANSFER.ORGANISATION_ID, organisationId)
                .set(CASH_TRANSFER.FROM_TILL_ID, transfer.fromTillId)
                .set(CASH_TRANSFER.TO_TILL_ID, transfer.toTillId)
                .set(CASH_TRANSFER.AMOUNT, transfer.amount)
                .set(CASH_TRANSFER.REQUEST_REASON, transfer.reason)
                .set(CASH_TRANSFER.STATUS, CashTransferStatus.PENDING.name)
                .set(CASH_TRANSFER.PROPOSED_BY, actorId)
                .set(CASH_TRANSFER.PROPOSED_AT, now)
                .set(CASH_TRANSFER.CREATED_AT, now)
                .set(CASH_TRANSFER.CREATED_BY, actorId)
                .set(CASH_TRANSFER.UPDATED_AT, now)
                .set(CASH_TRANSFER.UPDATED_BY, actorId)
                .returning(CASH_TRANSFER.ID)
                .fetchSingle()
                .id
        return checkNotNull(find(organisationId, checkNotNull(id)))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): CashTransfer? = select(organisationId, CASH_TRANSFER.ID.eq(id)).fetchOne { it.toTransfer() }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): CashTransfer? =
        select(organisationId, CASH_TRANSFER.ID.eq(id))
            .forUpdate()
            .of(CASH_TRANSFER)
            .fetchOne { it.toTransfer() }

    override fun list(
        organisationId: UUID,
        status: CashTransferStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<CashTransfer> {
        var condition = DSL.noCondition()
        status?.let { condition = condition.and(CASH_TRANSFER.STATUS.eq(it.name)) }
        visibleBranchIds?.let { condition = condition.and(hasEndIn(organisationId, it)) }
        val matching = select(organisationId, condition)
        return PaymentPage(
            totalItems = dsl.fetchCount(matching).toLong(),
            items =
                matching
                    .orderBy(CASH_TRANSFER.PROPOSED_AT.desc(), CASH_TRANSFER.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toTransfer() },
        )
    }

    override fun decide(
        transfer: CashTransfer,
        to: CashTransferStatus,
        actorId: UUID,
        reason: String?,
    ): CashTransfer {
        val alone = to == CashTransferStatus.APPROVED && transfer.requestedBy == actorId
        return write(
            transfer,
            to,
            actorId,
            mapOf(
                CASH_TRANSFER.DECIDED_BY to actorId,
                CASH_TRANSFER.DECIDED_AT to DSL.currentOffsetDateTime(),
                CASH_TRANSFER.DECISION_REASON to reason,
                CASH_TRANSFER.SELF_APPROVED to alone,
            ),
        )
    }

    override fun receive(
        transfer: CashTransfer,
        journalEntryId: UUID,
        actorId: UUID,
    ): CashTransfer =
        write(
            transfer,
            CashTransferStatus.RECEIVED,
            actorId,
            mapOf(
                CASH_TRANSFER.RECEIVED_BY to actorId,
                CASH_TRANSFER.RECEIVED_AT to DSL.currentOffsetDateTime(),
                CASH_TRANSFER.RECEIVED_JOURNAL_ID to journalEntryId,
            ),
        )

    override fun cancel(
        transfer: CashTransfer,
        reason: String,
        actorId: UUID,
    ): CashTransfer =
        write(
            transfer,
            CashTransferStatus.CANCELLED,
            actorId,
            mapOf(
                CASH_TRANSFER.CANCELLED_BY to actorId,
                CASH_TRANSFER.CANCELLED_AT to DSL.currentOffsetDateTime(),
                CASH_TRANSFER.CANCEL_REASON to reason,
            ),
        )

    private fun write(
        transfer: CashTransfer,
        to: CashTransferStatus,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): CashTransfer {
        val written =
            dsl
                .update(CASH_TRANSFER)
                .set(CASH_TRANSFER.STATUS, to.name)
                .set(values)
                .set(CASH_TRANSFER.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(CASH_TRANSFER.UPDATED_BY, actorId)
                .set(CASH_TRANSFER.ROW_VERSION, CASH_TRANSFER.ROW_VERSION.plus(1))
                .where(CASH_TRANSFER.ORGANISATION_ID.eq(transfer.organisationId))
                .and(CASH_TRANSFER.ID.eq(transfer.id))
                .and(CASH_TRANSFER.ROW_VERSION.eq(transfer.rowVersion))
                .execute()
        check(written == 1) { "The locked cash transfer was not written." }
        return checkNotNull(find(transfer.organisationId, transfer.id))
    }

    private fun hasEndIn(
        organisationId: UUID,
        branchIds: Set<UUID>,
    ): Condition {
        val visible =
            DSL
                .select(TILL.ID)
                .from(TILL)
                .where(TILL.ORGANISATION_ID.eq(organisationId))
                .and(TILL.BRANCH_ID.`in`(branchIds))
        return CASH_TRANSFER.FROM_TILL_ID
            .`in`(visible)
            .or(CASH_TRANSFER.TO_TILL_ID.`in`(visible))
    }

    private fun select(
        organisationId: UUID,
        condition: Condition,
    ): SelectConditionStep<out Record> =
        dsl
            .select(CASH_TRANSFER.asterisk(), TILL.CURRENCY_CODE)
            .from(CASH_TRANSFER)
            .join(TILL)
            .on(TILL.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
            .and(TILL.ID.eq(CASH_TRANSFER.FROM_TILL_ID))
            .where(CASH_TRANSFER.ORGANISATION_ID.eq(organisationId))
            .and(CASH_TRANSFER.TO_TILL_ID.isNotNull)
            .and(condition)

    private fun Record.toTransfer() =
        CashTransfer(
            id = checkNotNull(get(CASH_TRANSFER.ID)),
            organisationId = checkNotNull(get(CASH_TRANSFER.ORGANISATION_ID)),
            fromTillId = checkNotNull(get(CASH_TRANSFER.FROM_TILL_ID)),
            toTillId = checkNotNull(get(CASH_TRANSFER.TO_TILL_ID)),
            amount = checkNotNull(get(CASH_TRANSFER.AMOUNT)),
            currencyCode = checkNotNull(get(TILL.CURRENCY_CODE)),
            requestReason = get(CASH_TRANSFER.REQUEST_REASON),
            status = CashTransferStatus.valueOf(checkNotNull(get(CASH_TRANSFER.STATUS))),
            requestedBy = checkNotNull(get(CASH_TRANSFER.PROPOSED_BY)),
            requestedAt = checkNotNull(get(CASH_TRANSFER.PROPOSED_AT)).toInstant(),
            decision =
                get(CASH_TRANSFER.DECIDED_BY)?.let {
                    CashTransferDecision(
                        by = it,
                        at = checkNotNull(get(CASH_TRANSFER.DECIDED_AT)).toInstant(),
                        reason = get(CASH_TRANSFER.DECISION_REASON),
                        selfApproved = checkNotNull(get(CASH_TRANSFER.SELF_APPROVED)),
                    )
                },
            receipt =
                get(CASH_TRANSFER.RECEIVED_BY)?.let {
                    CashTransferReceipt(
                        by = it,
                        at = checkNotNull(get(CASH_TRANSFER.RECEIVED_AT)).toInstant(),
                        journalEntryId = checkNotNull(get(CASH_TRANSFER.RECEIVED_JOURNAL_ID)),
                    )
                },
            cancellation =
                get(CASH_TRANSFER.CANCELLED_BY)?.let {
                    CashTransferCancellation(
                        by = it,
                        at = checkNotNull(get(CASH_TRANSFER.CANCELLED_AT)).toInstant(),
                        reason = checkNotNull(get(CASH_TRANSFER.CANCEL_REASON)),
                    )
                },
            rowVersion = checkNotNull(get(CASH_TRANSFER.ROW_VERSION)),
        )
}
