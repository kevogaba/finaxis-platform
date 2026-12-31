package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanDue
import com.finaxis.platform.lending.application.accounts.LoanProgressStore
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** How far loans are (`V141`, `V143`); tenant-scoped throughout. */
@Component
class JooqLoanProgressStore(
    private val dsl: DSLContext,
) : LoanProgressStore {
    override fun nextScheduleVersion(loan: LoanAccount): Int =
        1 +
            checkNotNull(
                dsl
                    .select(DSL.max(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION))
                    .from(LOAN_SCHEDULE_LINE)
                    .where(LOAN_SCHEDULE_LINE.ORGANISATION_ID.eq(loan.organisationId))
                    .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id))
                    .fetchOne()
                    ?.value1(),
            ) { "The loan has no schedule." }

    override fun isSettledUnder(
        loan: LoanAccount,
        version: Int,
    ): Boolean = dsl.fetchExists(LOAN_MOVEMENT, settling(loan, version))

    override fun returnTo(
        loan: LoanAccount,
        version: Int,
        actorId: UUID,
    ) {
        val lastDue =
            dsl
                .select(DSL.max(LOAN_SCHEDULE_LINE.DUE_ON))
                .from(LOAN_SCHEDULE_LINE)
                .where(LOAN_SCHEDULE_LINE.ORGANISATION_ID.eq(loan.organisationId))
                .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(loan.id))
                .and(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(version))
                .fetchSingle()
                .value1()
        changeLoan(loan, LoanStatus.ACTIVE, actorId) {
            set(LOAN_ACCOUNT.SCHEDULE_VERSION, version)
                .set(LOAN_ACCOUNT.MATURES_ON, checkNotNull(lastDue))
        }
        val (principal, interest) =
            dsl
                .select(
                    DSL.coalesce(DSL.sum(LOAN_MOVEMENT.PRINCIPAL), BigDecimal.ZERO),
                    DSL.coalesce(DSL.sum(LOAN_MOVEMENT.INTEREST), BigDecimal.ZERO),
                ).from(LOAN_MOVEMENT)
                .where(settling(loan, version))
                .fetchSingle { it.value1().negate() to it.value2().negate() }
        changeBalance(loan, actorId) {
            set(LOAN_BALANCE.SCHEDULED_PAID, principal + interest)
                .set(LOAN_BALANCE.SCHEDULED_PRINCIPAL_PAID, principal)
        }
    }

    override fun close(
        loan: LoanAccount,
        on: LocalDate,
        actorId: UUID,
    ) = changeLoan(loan, LoanStatus.ACTIVE, actorId) {
        set(LOAN_ACCOUNT.STATUS, LoanStatus.CLOSED.name).set(LOAN_ACCOUNT.CLOSED_ON, on)
    }

    override fun reopen(
        loan: LoanAccount,
        accruedTo: LocalDate,
        actorId: UUID,
    ) {
        changeLoan(loan, LoanStatus.CLOSED, actorId) {
            set(LOAN_ACCOUNT.STATUS, LoanStatus.ACTIVE.name).setNull(LOAN_ACCOUNT.CLOSED_ON)
        }
        changeBalance(loan, actorId) {
            val from = DSL.`val`(accruedTo, LOAN_BALANCE.ACCRUED_TO)
            set(LOAN_BALANCE.ACCRUED_TO, DSL.greatest(LOAN_BALANCE.ACCRUED_TO, from))
                .set(LOAN_BALANCE.PENALISED_TO, accruedTo.plusDays(1))
        }
    }

    override fun keepDue(
        loan: LoanAccount,
        due: LoanDue,
        actorId: UUID,
    ) = changeBalance(loan, actorId) {
        set(LOAN_BALANCE.PRINCIPAL_DUE, due.parts.principal)
            .set(LOAN_BALANCE.INTEREST_DUE, due.parts.interest)
            .set(LOAN_BALANCE.PAST_DUE_SINCE, due.pastDueSince)
            .set(LOAN_BALANCE.DAYS_PAST_DUE, due.daysPastDue)
    }

    /** The repayments and waivers under the schedule [version] that nobody undid. */
    private fun settling(
        loan: LoanAccount,
        version: Int,
    ): Condition {
        val undoing = LOAN_MOVEMENT.`as`("undoing")
        return LOAN_MOVEMENT.ORGANISATION_ID
            .eq(loan.organisationId)
            .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
            .and(LOAN_MOVEMENT.SCHEDULE_VERSION.eq(version))
            .and(
                LOAN_MOVEMENT.MOVEMENT_TYPE.`in`(
                    LoanMovementType.REPAYMENT.name,
                    LoanMovementType.WAIVER.name,
                ),
            ).andNotExists(
                dsl
                    .selectOne()
                    .from(undoing)
                    .where(undoing.ORGANISATION_ID.eq(LOAN_MOVEMENT.ORGANISATION_ID))
                    .and(undoing.LOAN_ACCOUNT_ID.eq(LOAN_MOVEMENT.LOAN_ACCOUNT_ID))
                    .and(undoing.REVERSES_MOVEMENT_ID.eq(LOAN_MOVEMENT.ID)),
            )
    }

    override fun repaidPrincipal(loan: LoanAccount): BigDecimal {
        val undone = LOAN_MOVEMENT.`as`("undone")
        // What a loan of the old books no longer owed when it was brought in was paid there.
        val paid =
            DSL
                .`when`(
                    LOAN_MOVEMENT.MOVEMENT_TYPE.eq(LoanMovementType.OPENING.name),
                    LOAN_MOVEMENT.PRINCIPAL.minus(loan.terms.approvedPrincipal),
                ).otherwise(LOAN_MOVEMENT.PRINCIPAL)
        return dsl
            .select(DSL.coalesce(DSL.sum(paid), BigDecimal.ZERO))
            .from(LOAN_MOVEMENT)
            .leftJoin(undone)
            .on(undone.ORGANISATION_ID.eq(LOAN_MOVEMENT.ORGANISATION_ID))
            .and(undone.ID.eq(LOAN_MOVEMENT.REVERSES_MOVEMENT_ID))
            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(loan.organisationId))
            .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
            .and(
                DSL
                    .coalesce(undone.MOVEMENT_TYPE, LOAN_MOVEMENT.MOVEMENT_TYPE)
                    .`in`(
                        LoanMovementType.REPAYMENT.name,
                        LoanMovementType.ARREARS_CAPITALISED.name,
                        LoanMovementType.OPENING.name,
                    ),
            ).fetchSingle()
            .value1()
            .negate()
    }

    private fun changeLoan(
        loan: LoanAccount,
        from: LoanStatus,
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
                .and(LOAN_ACCOUNT.STATUS.eq(from.name))
                .execute()
        check(updated == 1) { "The loan is not $from." }
    }

    private fun changeBalance(
        loan: LoanAccount,
        actorId: UUID,
        what: UpdateSetMoreStep<LoanBalanceRecord>.() -> UpdateSetMoreStep<LoanBalanceRecord>,
    ) {
        val updated =
            dsl
                .update(LOAN_BALANCE)
                .set(LOAN_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(LOAN_BALANCE.UPDATED_BY, actorId)
                .set(LOAN_BALANCE.ROW_VERSION, LOAN_BALANCE.ROW_VERSION.plus(1))
                .what()
                .where(LOAN_BALANCE.ORGANISATION_ID.eq(loan.organisationId))
                .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
                .execute()
        check(updated == 1) { "The loan has no balance row." }
    }
}
