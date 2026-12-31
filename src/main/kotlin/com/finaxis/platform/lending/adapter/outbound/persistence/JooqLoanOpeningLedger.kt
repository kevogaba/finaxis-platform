package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.records.LoanMovementRecord
import com.finaxis.platform.jooq.tables.records.LoanScheduleLineRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.application.opening.LoanOpeningLedger
import com.finaxis.platform.lending.application.opening.LoanToOpen
import com.finaxis.platform.lending.application.opening.StatedLoanOpening
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Opens and undoes the loans of an opening batch, a page of them with each statement. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class JooqLoanOpeningLedger(
    private val dsl: DSLContext,
) : LoanOpeningLedger {
    override fun taken(
        organisationId: UUID,
        numbers: Set<String>,
    ): Set<String> =
        dsl
            .select(LOAN_ACCOUNT.LOAN_NUMBER)
            .from(LOAN_ACCOUNT)
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.LOAN_NUMBER.`in`(numbers))
            .and(LOAN_ACCOUNT.STATUS.ne(LoanStatus.CANCELLED.name))
            .fetchSet { checkNotNull(it.value1()) }

    override fun open(
        posting: OpeningDetailPosting,
        loans: List<LoanToOpen>,
    ) {
        val rows = OpeningRows(dsl, posting)
        dsl.batchInsert(loans.map(rows::account)).execute()
        dsl.batchInsert(loans.flatMap(rows::schedule)).execute()
        val movements = loans.map(rows::movement)
        dsl.batchInsert(movements).execute()
        dsl
            .batchInsert(loans.zip(movements) { loan, made -> rows.balance(loan, made.id) })
            .execute()
    }

    override fun untouched(
        posting: OpeningDetailPosting,
        lines: List<StatedLoanOpening>,
    ): Boolean {
        val stated = lines.associateBy { it.id }
        val same =
            dsl
                .select(LOAN_BALANCE.LOAN_ACCOUNT_ID, LOAN_BALANCE.INTEREST_ACCRUED)
                .from(LOAN_BALANCE)
                .join(LOAN_ACCOUNT)
                .on(LOAN_ACCOUNT.ORGANISATION_ID.eq(LOAN_BALANCE.ORGANISATION_ID))
                .and(LOAN_ACCOUNT.ID.eq(LOAN_BALANCE.LOAN_ACCOUNT_ID))
                .join(LOAN_MOVEMENT)
                .on(LOAN_MOVEMENT.ORGANISATION_ID.eq(LOAN_BALANCE.ORGANISATION_ID))
                .and(LOAN_MOVEMENT.ID.eq(LOAN_BALANCE.LAST_MOVEMENT_ID))
                .where(LOAN_BALANCE.ORGANISATION_ID.eq(posting.organisationId))
                .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.`in`(stated.keys))
                .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))
                .and(LOAN_MOVEMENT.SOURCE_REFERENCE.eq(LoanReferences.opening(posting.batchId)))
                .orderBy(LOAN_BALANCE.LOAN_ACCOUNT_ID)
                .forUpdate()
                .of(LOAN_BALANCE)
                .fetch()
                .count { row ->
                    val line = stated.getValue(checkNotNull(row.value1()))
                    checkNotNull(row.value2()).compareTo(line.loan.owed.interest) == 0
                }
        return same == lines.size
    }

    override fun reverse(
        posting: OpeningDetailPosting,
        lines: List<StatedLoanOpening>,
    ) {
        val ids = lines.map { it.id }
        val opened =
            dsl
                .selectFrom(LOAN_MOVEMENT)
                .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(posting.organisationId))
                .and(LOAN_MOVEMENT.SOURCE_REFERENCE.eq(LoanReferences.opening(posting.batchId)))
                .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.`in`(ids))
                .orderBy(LOAN_MOVEMENT.LOAN_ACCOUNT_ID)
                .fetch()
        val branches = lines.associate { it.id to it.branchId }
        val rows = OpeningRows(dsl, posting)
        val undone =
            opened.map {
                rows.reversal(it, branches.getValue(checkNotNull(it.loanAccountId)))
            }
        dsl.batchInsert(undone).execute()
        dsl.batch(undone.map { empty(posting, it) }).execute()
        cancel(posting, ids)
    }

    private fun empty(
        posting: OpeningDetailPosting,
        by: LoanMovementRecord,
    ) = dsl
        .update(LOAN_BALANCE)
        .set(LOAN_BALANCE.PRINCIPAL_OUTSTANDING, BigDecimal.ZERO)
        .set(LOAN_BALANCE.INTEREST_ACCRUED, BigDecimal.ZERO)
        .set(LOAN_BALANCE.FEES_DUE, BigDecimal.ZERO)
        .set(LOAN_BALANCE.PENALTY_DUE, BigDecimal.ZERO)
        .set(LOAN_BALANCE.PRINCIPAL_DUE, BigDecimal.ZERO)
        .set(LOAN_BALANCE.INTEREST_DUE, BigDecimal.ZERO)
        .setNull(LOAN_BALANCE.PAST_DUE_SINCE)
        .set(LOAN_BALANCE.DAYS_PAST_DUE, 0)
        .set(LOAN_BALANCE.LAST_MOVEMENT_ID, by.id)
        .set(LOAN_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
        .set(LOAN_BALANCE.UPDATED_BY, posting.actorId)
        .set(LOAN_BALANCE.ROW_VERSION, LOAN_BALANCE.ROW_VERSION.plus(1))
        .where(LOAN_BALANCE.ORGANISATION_ID.eq(posting.organisationId))
        .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(by.loanAccountId))

    private fun cancel(
        posting: OpeningDetailPosting,
        ids: List<UUID>,
    ) {
        val cancelled =
            dsl
                .update(LOAN_ACCOUNT)
                .set(LOAN_ACCOUNT.STATUS, LoanStatus.CANCELLED.name)
                .set(LOAN_ACCOUNT.CLOSED_ON, posting.openingDate)
                .set(LOAN_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(LOAN_ACCOUNT.UPDATED_BY, posting.actorId)
                .set(LOAN_ACCOUNT.ROW_VERSION, LOAN_ACCOUNT.ROW_VERSION.plus(1))
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(posting.organisationId))
                .and(LOAN_ACCOUNT.ID.`in`(ids))
                .execute()
        check(cancelled == ids.size) { "A loan of the opening is missing." }
    }
}

/** The rows of the loans that [posting] opens. */
private class OpeningRows(
    private val dsl: DSLContext,
    private val posting: OpeningDetailPosting,
) {
    private val now = OffsetDateTime.now()

    fun account(opened: LoanToOpen): LoanAccountRecord {
        val line = opened.line
        val row = dsl.newRecord(LOAN_ACCOUNT)
        row.id = line.id
        row.organisationId = posting.organisationId
        row.loanNumber = line.loan.number
        row.memberId = line.loan.memberId
        row.branchId = line.branchId
        row.loanProductVersionId = opened.productVersionId
        row.currencyCode = line.currencyCode
        row.annualRate = line.loan.annualRate
        row.approvedPrincipal = line.loan.originalPrincipal
        row.instalments = opened.schedule.size.toShort()
        row.scheduleVersion = FIRST_SCHEDULE
        row.status = LoanStatus.ACTIVE.name
        row.disbursedOn = line.loan.disbursedOn
        row.maturesOn = opened.schedule.last().dueOn
        row.createdAt = now
        row.createdBy = posting.actorId
        row.updatedAt = now
        row.updatedBy = posting.actorId
        return row
    }

    fun schedule(opened: LoanToOpen): List<LoanScheduleLineRecord> =
        opened.schedule.map { instalment ->
            val row = dsl.newRecord(LOAN_SCHEDULE_LINE)
            row.organisationId = posting.organisationId
            row.loanAccountId = opened.line.id
            row.scheduleVersion = FIRST_SCHEDULE
            row.instalmentNumber = instalment.number.toShort()
            row.periodFrom = instalment.periodFrom
            row.dueOn = instalment.dueOn
            row.principalDue = instalment.principalDue
            row.interestDue = instalment.interestDue
            row.feesDue = instalment.feesDue
            row.interestEarned = instalment.interestEarned
            row.createdAt = now
            row.createdBy = posting.actorId
            row
        }

    fun movement(opened: LoanToOpen): LoanMovementRecord {
        val owed = opened.line.loan.owed
        val row = newMovement(opened.line.id, opened.line.branchId)
        row.movementType = LoanMovementType.OPENING.name
        row.principal = owed.principal
        row.interest = owed.interest
        row.fees = owed.fees
        row.penalty = owed.penalty
        row.sourceReference = LoanReferences.opening(posting.batchId)
        return row
    }

    fun reversal(
        of: LoanMovementRecord,
        branchId: UUID,
    ): LoanMovementRecord {
        val undone = checkNotNull(of.id)
        val row = newMovement(checkNotNull(of.loanAccountId), branchId)
        row.movementType = LoanMovementType.REVERSAL.name
        row.principal = of.principal?.negate()
        row.interest = of.interest?.negate()
        row.fees = of.fees?.negate()
        row.penalty = of.penalty?.negate()
        row.sourceReference = LoanReferences.reversalOf(undone)
        row.reversesMovementId = undone
        return row
    }

    private fun newMovement(
        loanId: UUID,
        branchId: UUID,
    ): LoanMovementRecord {
        val row = dsl.newRecord(LOAN_MOVEMENT)
        // Generated here because the balance written in the same batch names it.
        row.id = uuidV7()
        row.organisationId = posting.organisationId
        row.loanAccountId = loanId
        row.valueDate = posting.openingDate
        row.clearsLoan = false
        row.scheduleVersion = FIRST_SCHEDULE
        row.journalEntryId = posting.journalByBranch.getValue(branchId)
        row.createdAt = now
        row.createdBy = posting.actorId
        return row
    }

    /** The old books worked out everything up to and with the opening date. */
    fun balance(
        opened: LoanToOpen,
        movementId: UUID?,
    ): LoanBalanceRecord {
        val loan = opened.line.loan
        val row = dsl.newRecord(LOAN_BALANCE)
        row.organisationId = posting.organisationId
        row.loanAccountId = opened.line.id
        row.principalOutstanding = loan.owed.principal
        row.interestAccrued = loan.owed.interest
        row.feesDue = loan.owed.fees
        row.penaltyDue = loan.owed.penalty
        row.scheduledPaid = BigDecimal.ZERO
        row.scheduledPrincipalPaid = BigDecimal.ZERO
        row.principalDue = loan.overdue.principal
        row.interestDue = loan.overdue.interest
        row.pastDueSince = loan.overdue.since
        row.daysPastDue =
            loan.overdue.since
                ?.let { ChronoUnit.DAYS.between(it, posting.openingDate).toInt() }
                ?: 0
        row.accruedAhead = BigDecimal.ZERO
        row.accruedTo = posting.openingDate
        row.feesChargedTo = posting.openingDate
        row.penalisedTo = posting.openingDate
        row.lastMovementId = movementId
        row.createdAt = now
        row.createdBy = posting.actorId
        row.updatedAt = now
        row.updatedBy = posting.actorId
        return row
    }

    private companion object {
        const val FIRST_SCHEDULE = 1
    }
}
