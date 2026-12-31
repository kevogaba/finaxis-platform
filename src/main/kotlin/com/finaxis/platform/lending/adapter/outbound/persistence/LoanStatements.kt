package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerMovement
import com.finaxis.platform.accounting.SubledgerMovementPage
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementCursor
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.SubledgerStatementQuery
import com.finaxis.platform.common.persistence.SnapshotRowVisibility
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * States the principal of a loan to accounting's statement contract (#618, ADR 0069 N17). The
 * position's reference is the loan's number, which every loan journal carries. A cancelled
 * loan has nothing to state: another may have its number. Interest is posted in one line for many
 * loans, so there is no statement of it.
 *
 * There is no checkpoint: the opening balance is the sum of the loan's own movements, one range of
 * `idx_loan_movement_account_date`. A movement that changed no principal is no line. What is owed
 * is a debit, so the signs are the ledger's own. The caller holds the transaction to one snapshot
 * (`SubledgerStatementReader`).
 */
@Component
class LoanStatements(
    private val dsl: DSLContext,
) : SubledgerStatementProvider {
    override val providerName = "loan-principal"

    override fun supports(kind: ControlSubledgerKind) = kind == ControlSubledgerKind.LOAN_PRINCIPAL

    override fun openingBalanceAt(
        position: SubledgerPosition,
        branchId: UUID?,
        asOfDate: LocalDate,
    ): BigDecimal =
        dsl
            .select(DSL.coalesce(DSL.sum(LOAN_MOVEMENT.PRINCIPAL), BigDecimal.ZERO))
            .from(LOAN_MOVEMENT)
            .where(movementsOf(position, branchId))
            .and(LOAN_MOVEMENT.VALUE_DATE.le(asOfDate))
            .fetchSingle()
            .value1()

    override fun movements(query: SubledgerStatementQuery): SubledgerMovementPage {
        val pageSize = requireNotNull(query.pageSize) { "The statement reader sets a page size." }
        val loan = loanOf(query.position) ?: return SubledgerMovementPage(emptyList(), null)
        val fetched =
            dsl
                .selectFrom(LOAN_MOVEMENT)
                .where(movementsOf(query.position, query.branchId))
                .and(LOAN_MOVEMENT.VALUE_DATE.between(query.fromDate, query.toDate))
                .and(query.cursor?.let { PLACE.gt(it.place()) } ?: DSL.noCondition())
                .orderBy(LOAN_MOVEMENT.VALUE_DATE, LOAN_MOVEMENT.ID)
                // One more than the page, to know whether another follows.
                .limit(pageSize + 1)
                .fetch {
                    SubledgerMovement(
                        movementId = checkNotNull(it.id),
                        postingDate = checkNotNull(it.valueDate),
                        signedAmount = checkNotNull(it.principal),
                        currencyCode = loan.currencyCode,
                        narrative = it.movementType,
                        branchId = loan.branchId,
                        journalEntryId = it.journalEntryId,
                    )
                }
        val page = fetched.take(pageSize)
        return SubledgerMovementPage(
            movements = page,
            nextCursor =
                page.lastOrNull().takeIf { fetched.size > pageSize }?.let {
                    SubledgerStatementCursor(it.postingDate, it.movementId)
                },
        )
    }

    override fun currentWatermark(): String =
        checkNotNull(dsl.fetchValue(SnapshotRowVisibility.LIVE_SNAPSHOT))

    override fun recordedBehindConsumedRange(
        position: SubledgerPosition,
        branchId: UUID?,
        cursor: SubledgerStatementCursor,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(LOAN_MOVEMENT)
                .where(movementsOf(position, branchId))
                .and(PLACE.le(cursor.place()))
                .and(SnapshotRowVisibility.notVisibleIn(cursor.recordedThrough)),
        )

    /** The loan is a subquery, not a join, so that `xmin` is the movement's own. */
    private fun movementsOf(
        position: SubledgerPosition,
        branchId: UUID?,
    ): Condition =
        LOAN_MOVEMENT.ORGANISATION_ID
            .eq(position.organisationId)
            .and(LOAN_MOVEMENT.PRINCIPAL.ne(BigDecimal.ZERO))
            .and(
                LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(
                    dsl
                        .select(LOAN_ACCOUNT.ID)
                        .from(LOAN_ACCOUNT)
                        .where(stated(position))
                        .and(branchId?.let(LOAN_ACCOUNT.BRANCH_ID::eq) ?: DSL.noCondition()),
                ),
            )

    private fun loanOf(position: SubledgerPosition): StatedLoan? =
        dsl
            .select(LOAN_ACCOUNT.BRANCH_ID, LOAN_ACCOUNT.CURRENCY_CODE)
            .from(LOAN_ACCOUNT)
            .where(stated(position))
            .fetchOne { StatedLoan(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    private fun stated(position: SubledgerPosition): Condition =
        LOAN_ACCOUNT.ORGANISATION_ID
            .eq(position.organisationId)
            .and(LOAN_ACCOUNT.LOAN_NUMBER.eq(position.reference))
            .and(LOAN_ACCOUNT.STATUS.ne(LoanStatus.CANCELLED.name))

    private fun SubledgerStatementCursor.place() = DSL.row(postingDate, movementId)

    private data class StatedLoan(
        val branchId: UUID,
        val currencyCode: String,
    )

    private companion object {
        val PLACE = DSL.row(LOAN_MOVEMENT.VALUE_DATE, LOAN_MOVEMENT.ID)
    }
}
