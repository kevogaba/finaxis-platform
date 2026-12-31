package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanEarningsStore
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanReferences
import org.jooq.DSLContext
import org.jooq.Query
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** How far the interest and charges of loans are (`V141`, `V144`); tenant-scoped throughout. */
@Component
class JooqLoanEarningsStore(
    private val dsl: DSLContext,
) : LoanEarningsStore {
    override fun lockAll(
        organisationId: UUID,
        loanIds: List<UUID>,
    ): List<LoanAccount> {
        val held =
            dsl
                .select(LOAN_BALANCE.LOAN_ACCOUNT_ID)
                .from(LOAN_BALANCE)
                .where(LOAN_BALANCE.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.`in`(loanIds))
                .orderBy(LOAN_BALANCE.LOAN_ACCOUNT_ID)
                .forUpdate()
                .fetch(LOAN_BALANCE.LOAN_ACCOUNT_ID)
        return dsl
            .selectLoans()
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.ID.`in`(held))
            .orderBy(LOAN_ACCOUNT.ID)
            .fetch(::toLoanAccount)
    }

    override fun schedulesOf(loans: List<LoanAccount>): Map<UUID, List<LoanInstalment>> {
        val organisationId = loans.firstOrNull()?.organisationId ?: return emptyMap()
        return dsl
            .select(LOAN_SCHEDULE_LINE)
            .from(LOAN_SCHEDULE_LINE)
            .join(LOAN_ACCOUNT)
            .on(LOAN_ACCOUNT.ORGANISATION_ID.eq(LOAN_SCHEDULE_LINE.ORGANISATION_ID))
            .and(LOAN_ACCOUNT.ID.eq(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID))
            .and(LOAN_ACCOUNT.SCHEDULE_VERSION.eq(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION))
            .where(LOAN_SCHEDULE_LINE.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.`in`(loans.map { it.id }))
            .orderBy(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID, LOAN_SCHEDULE_LINE.INSTALMENT_NUMBER)
            .fetch { it.value1() }
            .groupBy({ checkNotNull(it.loanAccountId) }, ::toInstalment)
    }

    override fun requested(
        organisationId: UUID,
        loanIds: Set<UUID>,
    ): Map<UUID, BigDecimal> =
        dsl
            .select(
                LOAN_ACCOUNT.ID,
                DSL.coalesce(LOAN_APPLICATION.APPROVED_AMOUNT, LOAN_ACCOUNT.APPROVED_PRINCIPAL),
            ).from(LOAN_ACCOUNT)
            .leftJoin(LOAN_APPLICATION)
            .on(LOAN_APPLICATION.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
            .and(LOAN_APPLICATION.ID.eq(LOAN_ACCOUNT.LOAN_APPLICATION_ID))
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.ID.`in`(loanIds))
            .fetch()
            .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }

    override fun penalised(
        organisationId: UUID,
        loanIds: Set<UUID>,
    ): Map<UUID, Map<LocalDate, BigDecimal>> {
        val all = broughtIn(organisationId, loanIds) + chargedHere(organisationId, loanIds)
        return all
            .groupBy { (loanId) -> loanId }
            .mapValues { (_, ofLoan) ->
                ofLoan
                    .groupBy { (_, dueOn) -> dueOn }
                    .mapValues { (_, ofLine) -> ofLine.sumOf { (_, _, amount) -> amount } }
            }
    }

    private fun chargedHere(
        organisationId: UUID,
        loanIds: Set<UUID>,
    ): List<Triple<UUID, LocalDate, BigDecimal>> =
        dsl
            .select(
                LOAN_MOVEMENT.LOAN_ACCOUNT_ID,
                LOAN_MOVEMENT.SOURCE_REFERENCE,
                LOAN_MOVEMENT.PENALTY,
            ).from(LOAN_MOVEMENT)
            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.`in`(loanIds))
            .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq(LoanMovementType.PENALTY.name))
            .fetch {
                Triple(
                    checkNotNull(it.value1()),
                    LoanReferences.penalisedInstalment(checkNotNull(it.value2())),
                    checkNotNull(it.value3()),
                )
            }

    /**
     * The penalties that loans of the old books came with. They count for the one instalment that
     * asks for all that was late then; a loan that was not late has none.
     */
    private fun broughtIn(
        organisationId: UUID,
        loanIds: Set<UUID>,
    ): List<Triple<UUID, LocalDate, BigDecimal>> =
        dsl
            .select(LOAN_MOVEMENT.LOAN_ACCOUNT_ID, LOAN_SCHEDULE_LINE.DUE_ON, LOAN_MOVEMENT.PENALTY)
            .from(LOAN_MOVEMENT)
            .join(LOAN_SCHEDULE_LINE)
            .on(LOAN_SCHEDULE_LINE.ORGANISATION_ID.eq(LOAN_MOVEMENT.ORGANISATION_ID))
            .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(LOAN_MOVEMENT.LOAN_ACCOUNT_ID))
            .and(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(LOAN_MOVEMENT.SCHEDULE_VERSION))
            .and(LOAN_SCHEDULE_LINE.DUE_ON.le(LOAN_MOVEMENT.VALUE_DATE))
            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.`in`(loanIds))
            .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq(LoanMovementType.OPENING.name))
            .fetch {
                Triple(
                    checkNotNull(it.value1()),
                    checkNotNull(it.value2()),
                    checkNotNull(it.value3()),
                )
            }

    override fun keep(
        loans: List<LoanAccount>,
        actorId: UUID,
    ) {
        val kept = dsl.batch(loans.map { kept(it, actorId) }).execute()
        check(kept.all { it == 1 }) { "A loan has no balance row." }
    }

    private fun kept(
        loan: LoanAccount,
        actorId: UUID,
    ): Query {
        val position = loan.position
        val earnings = position.earnings
        val delinquency = earnings.delinquency
        return change(actorId)
            .set(LOAN_BALANCE.INTEREST_ACCRUED, position.owed.interest)
            .set(LOAN_BALANCE.PRINCIPAL_DUE, position.principalDue)
            .set(LOAN_BALANCE.INTEREST_DUE, position.interestDue)
            .set(LOAN_BALANCE.PAST_DUE_SINCE, position.pastDueSince)
            .set(LOAN_BALANCE.DAYS_PAST_DUE, position.daysPastDue)
            .set(LOAN_BALANCE.ACCRUED_TO, earnings.accruedTo)
            .set(LOAN_BALANCE.ACCRUED_AHEAD, earnings.ahead)
            .set(LOAN_BALANCE.PENALISED_TO, earnings.penalisedTo)
            .set(LOAN_BALANCE.DELINQUENT_SINCE, delinquency?.since)
            .set(LOAN_BALANCE.OWED_WHEN_DELINQUENT, delinquency?.owedThen)
            .set(LOAN_BALANCE.CHARGED_SINCE, delinquency?.chargedSince)
            .of(loan)
    }

    override fun chargedTo(
        loan: LoanAccount,
        dueOn: LocalDate,
        actorId: UUID,
    ) = change(actorId).set(LOAN_BALANCE.FEES_CHARGED_TO, dueOn).of(loan).requireOne()

    override fun suspend(
        loan: LoanAccount,
        from: LocalDate?,
        actorId: UUID,
    ) = change(actorId).set(LOAN_BALANCE.ACCRUAL_SUSPENDED_FROM, from).of(loan).requireOne()

    private fun change(actorId: UUID): UpdateSetMoreStep<LoanBalanceRecord> =
        dsl
            .update(LOAN_BALANCE)
            .set(LOAN_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_BALANCE.UPDATED_BY, actorId)
            .set(LOAN_BALANCE.ROW_VERSION, LOAN_BALANCE.ROW_VERSION.plus(1))

    private fun UpdateSetMoreStep<LoanBalanceRecord>.of(loan: LoanAccount): Query =
        where(LOAN_BALANCE.ORGANISATION_ID.eq(loan.organisationId))
            .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))

    private fun Query.requireOne() = check(execute() == 1) { "The loan has no balance row." }
}
