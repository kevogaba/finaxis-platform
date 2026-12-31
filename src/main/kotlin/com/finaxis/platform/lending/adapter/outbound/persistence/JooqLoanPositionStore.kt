package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanScheduleLineRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanPositionStore
import com.finaxis.platform.lending.application.accounts.NewLoanAccount
import com.finaxis.platform.lending.application.accounts.NewLoanMovement
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The loan sub-ledger's writes (`V141`); tenant-scoped throughout. */
@Component
class JooqLoanPositionStore(
    private val dsl: DSLContext,
) : LoanPositionStore {
    override fun lock(
        organisationId: UUID,
        loanId: UUID,
    ): LoanAccount? =
        dsl
            .select(LOAN_BALANCE.LOAN_ACCOUNT_ID)
            .from(LOAN_BALANCE)
            .where(LOAN_BALANCE.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loanId))
            .forUpdate()
            .fetchOne()
            // Read after the lock, so that the loan is what the last holder left.
            ?.let { read(organisationId, loanId) }

    override fun lockOfApplication(
        organisationId: UUID,
        applicationId: UUID,
    ): LoanAccount? =
        dsl
            .select(LOAN_ACCOUNT.ID)
            .from(LOAN_ACCOUNT)
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.LOAN_APPLICATION_ID.eq(applicationId))
            .and(LOAN_ACCOUNT.STATUS.ne(LoanStatus.CANCELLED.name))
            .fetchOne()
            ?.value1()
            ?.let { lock(organisationId, it) }

    override fun lastNumbered(
        organisationId: UUID,
        stem: String,
    ): Int {
        val taken =
            dsl
                .select(LOAN_ACCOUNT.LOAN_NUMBER)
                .from(LOAN_ACCOUNT)
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_ACCOUNT.LOAN_NUMBER.startsWith(stem))
                .fetchSet { checkNotNull(it.value1()).removePrefix(stem) }
        // An old number may end in any digits, so the counter goes on past those it can't read.
        val highest = taken.filter(COUNTER::matches).maxOfOrNull(String::toInt) ?: 0
        return generateSequence(highest) { it + 1 }.first { "${it + 1}" !in taken }
    }

    override fun open(loan: NewLoanAccount): LoanAccount {
        val now = OffsetDateTime.now()
        val row = dsl.newRecord(LOAN_ACCOUNT)
        row.organisationId = loan.organisationId
        row.loanNumber = loan.loanNumber
        row.memberId = loan.memberId
        row.branchId = loan.branchId
        row.loanApplicationId = loan.applicationId
        row.loanProductVersionId = loan.productVersionId
        row.currencyCode = loan.currencyCode
        row.annualRate = loan.terms.annualRate
        row.approvedPrincipal = loan.terms.approvedPrincipal
        row.instalments = loan.terms.instalments.toShort()
        row.scheduleVersion = FIRST_SCHEDULE
        row.replacesLoanId = loan.terms.replacesLoanId
        row.status = LoanStatus.ACTIVE.name
        row.disbursedOn = loan.terms.disbursedOn
        row.maturesOn = loan.terms.maturesOn
        row.createdAt = now
        row.createdBy = loan.openedBy
        row.updatedAt = now
        row.updatedBy = loan.openedBy
        row.insert()
        val id = checkNotNull(row.id)
        insertSchedule(
            ScheduleOf(loan.organisationId, id, FIRST_SCHEDULE),
            loan.schedule,
            loan.openedBy,
        )
        emptyBalance(loan, id, now)
        return read(loan.organisationId, id)
    }

    override fun movementBySource(
        loan: LoanAccount,
        sourceReference: String,
    ): LoanMovement? =
        dsl
            .selectFrom(LOAN_MOVEMENT)
            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(loan.organisationId))
            .and(LOAN_MOVEMENT.SOURCE_REFERENCE.eq(sourceReference))
            .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
            .fetchOne(::toLoanMovement)

    override fun apply(
        loan: LoanAccount,
        movement: NewLoanMovement,
    ): LoanMovement {
        val row = dsl.newRecord(LOAN_MOVEMENT)
        row.organisationId = loan.organisationId
        row.loanAccountId = loan.id
        row.movementType = movement.type.name
        row.principal = movement.parts.principal
        row.interest = movement.parts.interest
        row.fees = movement.parts.fees
        row.penalty = movement.parts.penalty
        row.valueDate = movement.valueDate
        row.sourceReference = movement.sourceReference
        row.paidFrom = movement.paidFrom?.name
        row.clearsLoan = movement.clearsLoan
        row.scheduleVersion = loan.scheduleVersion
        row.madeScheduleVersion = movement.madeScheduleVersion
        row.interestAdjustment = movement.interestAdjustment
        row.journalEntryId = movement.journalEntryId
        row.reversesMovementId = movement.reversesMovementId
        row.createdAt = OffsetDateTime.now()
        row.createdBy = movement.actorId
        row.insert()
        val applied = toLoanMovement(row)
        move(loan, movement, applied.id)
        return applied
    }

    private fun move(
        loan: LoanAccount,
        movement: NewLoanMovement,
        movementId: UUID,
    ) {
        val effect = movement.effect
        val settles = movement.settles
        val updated =
            dsl
                .update(LOAN_BALANCE)
                .set(
                    LOAN_BALANCE.PRINCIPAL_OUTSTANDING,
                    LOAN_BALANCE.PRINCIPAL_OUTSTANDING.plus(effect.principal),
                ).set(
                    LOAN_BALANCE.INTEREST_ACCRUED,
                    LOAN_BALANCE.INTEREST_ACCRUED.plus(effect.interest),
                ).set(
                    // The daily run counts what no journal says (V144).
                    LOAN_BALANCE.ACCRUED_AHEAD,
                    LOAN_BALANCE.ACCRUED_AHEAD
                        .plus(movement.interestAdjustment ?: BigDecimal.ZERO),
                ).set(LOAN_BALANCE.FEES_DUE, LOAN_BALANCE.FEES_DUE.plus(effect.fees))
                .set(LOAN_BALANCE.PENALTY_DUE, LOAN_BALANCE.PENALTY_DUE.plus(effect.penalty))
                .set(
                    LOAN_BALANCE.SCHEDULED_PAID,
                    LOAN_BALANCE.SCHEDULED_PAID.plus(settles.principal + settles.interest),
                ).set(
                    LOAN_BALANCE.SCHEDULED_PRINCIPAL_PAID,
                    LOAN_BALANCE.SCHEDULED_PRINCIPAL_PAID.plus(settles.principal),
                ).set(LOAN_BALANCE.LAST_MOVEMENT_ID, movementId)
                .set(LOAN_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(LOAN_BALANCE.UPDATED_BY, movement.actorId)
                .set(LOAN_BALANCE.ROW_VERSION, LOAN_BALANCE.ROW_VERSION.plus(1))
                .where(LOAN_BALANCE.ORGANISATION_ID.eq(loan.organisationId))
                .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
                .execute()
        check(updated == 1) { "The loan has no balance row." }
    }

    override fun reschedule(
        loan: LoanAccount,
        version: Int,
        schedule: List<LoanInstalment>,
        actorId: UUID,
    ): LoanAccount {
        insertSchedule(ScheduleOf(loan.organisationId, loan.id, version), schedule, actorId)
        change(loan, actorId) {
            set(LOAN_ACCOUNT.SCHEDULE_VERSION, version)
                .set(LOAN_ACCOUNT.MATURES_ON, schedule.last().dueOn)
        }
        val updated =
            dsl
                .update(LOAN_BALANCE)
                .set(LOAN_BALANCE.SCHEDULED_PAID, BigDecimal.ZERO)
                .set(LOAN_BALANCE.SCHEDULED_PRINCIPAL_PAID, BigDecimal.ZERO)
                .set(LOAN_BALANCE.PRINCIPAL_DUE, BigDecimal.ZERO)
                .set(LOAN_BALANCE.INTEREST_DUE, BigDecimal.ZERO)
                .setNull(LOAN_BALANCE.PAST_DUE_SINCE)
                .set(LOAN_BALANCE.DAYS_PAST_DUE, 0)
                .set(LOAN_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(LOAN_BALANCE.UPDATED_BY, actorId)
                .set(LOAN_BALANCE.ROW_VERSION, LOAN_BALANCE.ROW_VERSION.plus(1))
                .where(LOAN_BALANCE.ORGANISATION_ID.eq(loan.organisationId))
                .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
                .execute()
        check(updated == 1) { "The loan has no balance row." }
        return read(loan.organisationId, loan.id)
    }

    override fun cancel(
        loan: LoanAccount,
        on: LocalDate,
        actorId: UUID,
    ) = change(loan, actorId) {
        set(LOAN_ACCOUNT.STATUS, LoanStatus.CANCELLED.name).set(LOAN_ACCOUNT.CLOSED_ON, on)
    }

    private fun change(
        loan: LoanAccount,
        actorId: UUID,
        what: UpdateSetMoreStep<LoanAccountRecord>.() -> UpdateSetMoreStep<LoanAccountRecord>,
    ) {
        val updated =
            dsl
                .update(LOAN_ACCOUNT)
                .set(LOAN_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(LOAN_ACCOUNT.UPDATED_BY, actorId)
                .set(LOAN_ACCOUNT.ROW_VERSION, LOAN_ACCOUNT.ROW_VERSION.plus(1))
                .what()
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(loan.organisationId))
                .and(LOAN_ACCOUNT.ID.eq(loan.id))
                .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))
                .execute()
        check(updated == 1) { "The loan is not running." }
    }

    private fun insertSchedule(
        of: ScheduleOf,
        schedule: List<LoanInstalment>,
        actorId: UUID,
    ) {
        val now = OffsetDateTime.now()
        dsl.batchInsert(schedule.map { line(of, it, actorId, now) }).execute()
    }

    private fun line(
        of: ScheduleOf,
        instalment: LoanInstalment,
        actorId: UUID,
        now: OffsetDateTime,
    ): LoanScheduleLineRecord {
        val row = dsl.newRecord(LOAN_SCHEDULE_LINE)
        row.organisationId = of.organisationId
        row.loanAccountId = of.loanId
        row.scheduleVersion = of.version
        row.instalmentNumber = instalment.number.toShort()
        row.periodFrom = instalment.periodFrom
        row.dueOn = instalment.dueOn
        row.principalDue = instalment.principalDue
        row.interestDue = instalment.interestDue
        row.feesDue = instalment.feesDue
        row.interestEarned = instalment.interestEarned
        row.createdAt = now
        row.createdBy = actorId
        return row
    }

    private fun emptyBalance(
        loan: NewLoanAccount,
        loanId: UUID,
        now: OffsetDateTime,
    ) {
        val row = dsl.newRecord(LOAN_BALANCE)
        row.organisationId = loan.organisationId
        row.loanAccountId = loanId
        row.principalOutstanding = BigDecimal.ZERO
        row.interestAccrued = BigDecimal.ZERO
        row.feesDue = BigDecimal.ZERO
        row.penaltyDue = BigDecimal.ZERO
        row.scheduledPaid = BigDecimal.ZERO
        row.scheduledPrincipalPaid = BigDecimal.ZERO
        row.principalDue = BigDecimal.ZERO
        row.interestDue = BigDecimal.ZERO
        row.daysPastDue = 0
        row.accruedAhead = BigDecimal.ZERO
        row.createdAt = now
        row.createdBy = loan.openedBy
        row.updatedAt = now
        row.updatedBy = loan.openedBy
        row.insert()
    }

    private fun read(
        organisationId: UUID,
        loanId: UUID,
    ): LoanAccount =
        dsl
            .selectLoans()
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.ID.eq(loanId))
            .fetchSingle(::toLoanAccount)

    /** Which schedule of which loan. */
    private data class ScheduleOf(
        val organisationId: UUID,
        val loanId: UUID,
        val version: Int,
    )

    private companion object {
        const val FIRST_SCHEDULE = 1
        val COUNTER = Regex("^[0-9]{1,6}$")
    }
}
