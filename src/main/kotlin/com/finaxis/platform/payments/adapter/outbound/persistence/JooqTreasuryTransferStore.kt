package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.treasury.ArrivalLine
import com.finaxis.platform.payments.application.treasury.NewTreasuryTransfer
import com.finaxis.platform.payments.application.treasury.TreasuryEnd
import com.finaxis.platform.payments.application.treasury.TreasuryTransfer
import com.finaxis.platform.payments.application.treasury.TreasuryTransferFilter
import com.finaxis.platform.payments.application.treasury.TreasuryTransferStore
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementMatchStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** The rows of `cash_transfer` (`V114`) with a bank or float end; tenant-scoped throughout. */
@Component
@Suppress("TooManyFunctions") // One method per method of the port, and what they share.
class JooqTreasuryTransferStore(
    private val dsl: DSLContext,
) : TreasuryTransferStore {
    override fun insert(
        organisationId: UUID,
        transfer: NewTreasuryTransfer,
        actorId: UUID,
    ): TreasuryTransfer {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(CASH_TRANSFER)
                .set(CASH_TRANSFER.ORGANISATION_ID, organisationId)
                .set(CASH_TRANSFER.FROM_TILL_ID, transfer.from.tillId())
                .set(CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID, transfer.from.accountId())
                .set(CASH_TRANSFER.TO_TILL_ID, transfer.to.tillId())
                .set(CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID, transfer.to.accountId())
                .set(CASH_TRANSFER.AMOUNT, transfer.amount)
                .set(CASH_TRANSFER.EXPECTED_ON, transfer.expectedOn)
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
        forUpdate: Boolean,
    ): TreasuryTransfer? {
        val query = select(organisationId, CASH_TRANSFER.ID.eq(id))
        return if (forUpdate) {
            query.forUpdate().of(CASH_TRANSFER).fetchOne { it.toTransfer() }
        } else {
            query.fetchOne { it.toTransfer() }
        }
    }

    override fun findVisible(
        organisationId: UUID,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): TreasuryTransfer? =
        select(
            organisationId,
            CASH_TRANSFER.ID.eq(id).and(visible(organisationId, visibleBranchIds)),
        ).fetchOne { it.toTransfer() }

    override fun list(
        organisationId: UUID,
        filter: TreasuryTransferFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<TreasuryTransfer> {
        var condition = visible(organisationId, visibleBranchIds)
        filter.status?.let { condition = condition.and(CASH_TRANSFER.STATUS.eq(it.name)) }
        filter.expectedBefore?.let {
            condition = condition.and(CASH_TRANSFER.EXPECTED_ON.lt(it))
        }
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

    override fun hasOpen(
        organisationId: UUID,
        end: TreasuryEnd,
    ): Boolean {
        val (from, to) =
            when (end) {
                is TreasuryEnd.Vault -> {
                    CASH_TRANSFER.FROM_TILL_ID to CASH_TRANSFER.TO_TILL_ID
                }

                is TreasuryEnd.Account -> {
                    CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID to
                        CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID
                }
            }
        return dsl.fetchExists(
            DSL
                .selectOne()
                .from(CASH_TRANSFER)
                .where(CASH_TRANSFER.ORGANISATION_ID.eq(organisationId))
                .and(CASH_TRANSFER.STATUS.`in`(OPEN))
                .and(from.eq(end.id).or(to.eq(end.id))),
        )
    }

    override fun decide(
        transfer: TreasuryTransfer,
        to: CashTransferStatus,
        actorId: UUID,
        reason: String?,
    ): TreasuryTransfer {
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

    override fun send(
        transfer: TreasuryTransfer,
        journalId: UUID,
        reference: String?,
        actorId: UUID,
    ): TreasuryTransfer =
        write(
            transfer,
            CashTransferStatus.SENT,
            actorId,
            mapOf(
                CASH_TRANSFER.SENT_JOURNAL_ID to journalId,
                CASH_TRANSFER.EXTERNAL_REFERENCE to reference,
            ),
        )

    override fun receive(
        transfer: TreasuryTransfer,
        journalId: UUID,
        actorId: UUID,
    ): TreasuryTransfer =
        write(
            transfer,
            CashTransferStatus.RECEIVED,
            actorId,
            mapOf(
                CASH_TRANSFER.RECEIVED_BY to actorId,
                CASH_TRANSFER.RECEIVED_AT to DSL.currentOffsetDateTime(),
                CASH_TRANSFER.RECEIVED_JOURNAL_ID to journalId,
            ),
        )

    override fun cancel(
        transfer: TreasuryTransfer,
        reason: String,
        actorId: UUID,
    ): TreasuryTransfer =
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

    override fun lockLine(
        organisationId: UUID,
        lineId: UUID,
    ): ArrivalLine? =
        dsl
            .select(
                STATEMENT_LINE.SETTLEMENT_ACCOUNT_ID,
                STATEMENT_LINE.DIRECTION,
                STATEMENT_LINE.AMOUNT,
                STATEMENT_LINE.MATCH_STATUS,
            ).from(STATEMENT_LINE)
            .where(STATEMENT_LINE.ORGANISATION_ID.eq(organisationId))
            .and(STATEMENT_LINE.ID.eq(lineId))
            .forUpdate()
            .fetchOne {
                ArrivalLine(
                    id = lineId,
                    settlementAccountId = checkNotNull(it.value1()),
                    direction = StatementDirection.valueOf(checkNotNull(it.value2())),
                    amount = checkNotNull(it.value3()),
                    unmatched = it.value4() == StatementMatchStatus.UNMATCHED.name,
                )
            }

    override fun matchLine(
        transfer: TreasuryTransfer,
        lineId: UUID,
    ) {
        val written =
            dsl
                .update(STATEMENT_LINE)
                .set(STATEMENT_LINE.MATCH_STATUS, StatementMatchStatus.MATCHED.name)
                .set(STATEMENT_LINE.CASH_TRANSFER_ID, transfer.id)
                .set(STATEMENT_LINE.MATCHED_AT, DSL.currentOffsetDateTime())
                .where(STATEMENT_LINE.ORGANISATION_ID.eq(transfer.organisationId))
                .and(STATEMENT_LINE.ID.eq(lineId))
                .and(STATEMENT_LINE.MATCH_STATUS.eq(StatementMatchStatus.UNMATCHED.name))
                .execute()
        check(written == 1) { "The locked statement line was not matched." }
    }

    private fun write(
        transfer: TreasuryTransfer,
        to: CashTransferStatus,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): TreasuryTransfer {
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
        check(written == 1) { "The locked treasury transfer was not written." }
        return checkNotNull(find(transfer.organisationId, transfer.id))
    }

    /** That an end is in [branchIds]; every transfer of the tenant when it is null. */
    private fun visible(
        organisationId: UUID,
        branchIds: Set<UUID>?,
    ): Condition {
        if (branchIds == null) return DSL.noCondition()
        val tills =
            DSL
                .select(TILL.ID)
                .from(TILL)
                .where(TILL.ORGANISATION_ID.eq(organisationId))
                .and(TILL.BRANCH_ID.`in`(branchIds))
        val accounts =
            DSL
                .select(SETTLEMENT_ACCOUNT.ID)
                .from(SETTLEMENT_ACCOUNT)
                .where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SETTLEMENT_ACCOUNT.BRANCH_ID.`in`(branchIds))
        return DSL.or(
            CASH_TRANSFER.FROM_TILL_ID.`in`(tills),
            CASH_TRANSFER.TO_TILL_ID.`in`(tills),
            CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID.`in`(accounts),
            CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID.`in`(accounts),
        )
    }

    /** The currency is that of the account at either end; every end is in the functional one. */
    private fun select(
        organisationId: UUID,
        condition: Condition,
    ): SelectConditionStep<out Record> =
        dsl
            .select(CASH_TRANSFER.asterisk(), SETTLEMENT_ACCOUNT.CURRENCY_CODE)
            .from(CASH_TRANSFER)
            .join(SETTLEMENT_ACCOUNT)
            .on(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
            .and(
                SETTLEMENT_ACCOUNT.ID.eq(
                    DSL.coalesce(
                        CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID,
                        CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID,
                    ),
                ),
            ).where(CASH_TRANSFER.ORGANISATION_ID.eq(organisationId))
            .and(condition)

    private fun TreasuryEnd.tillId(): UUID? = (this as? TreasuryEnd.Vault)?.id

    private fun TreasuryEnd.accountId(): UUID? = (this as? TreasuryEnd.Account)?.id

    private fun end(
        tillId: UUID?,
        accountId: UUID?,
    ): TreasuryEnd = tillId?.let(TreasuryEnd::Vault) ?: TreasuryEnd.Account(checkNotNull(accountId))

    private fun Record.toTransfer() =
        TreasuryTransfer(
            id = checkNotNull(get(CASH_TRANSFER.ID)),
            organisationId = checkNotNull(get(CASH_TRANSFER.ORGANISATION_ID)),
            from =
                end(
                    get(CASH_TRANSFER.FROM_TILL_ID),
                    get(CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID),
                ),
            to = end(get(CASH_TRANSFER.TO_TILL_ID), get(CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID)),
            amount = checkNotNull(get(CASH_TRANSFER.AMOUNT)),
            currencyCode = checkNotNull(get(SETTLEMENT_ACCOUNT.CURRENCY_CODE)),
            expectedOn = checkNotNull(get(CASH_TRANSFER.EXPECTED_ON)),
            requestReason = get(CASH_TRANSFER.REQUEST_REASON),
            status = CashTransferStatus.valueOf(checkNotNull(get(CASH_TRANSFER.STATUS))),
            requestedBy = checkNotNull(get(CASH_TRANSFER.PROPOSED_BY)),
            requestedAt = checkNotNull(get(CASH_TRANSFER.PROPOSED_AT)).toInstant(),
            decision = toDecision(),
            externalReference = get(CASH_TRANSFER.EXTERNAL_REFERENCE),
            sentJournalId = get(CASH_TRANSFER.SENT_JOURNAL_ID),
            receipt = toArrival(),
            cancellation = toCancellation(),
            rowVersion = checkNotNull(get(CASH_TRANSFER.ROW_VERSION)),
        )

    private companion object {
        val OPEN =
            listOf(
                CashTransferStatus.PENDING,
                CashTransferStatus.APPROVED,
                CashTransferStatus.SENT,
            ).map { it.name }
    }
}
