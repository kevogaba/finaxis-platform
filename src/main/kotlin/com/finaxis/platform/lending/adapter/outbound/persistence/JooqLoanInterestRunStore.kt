package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.records.LoanAccrualRunRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.application.interest.LoanInterestRun
import com.finaxis.platform.lending.application.interest.LoanInterestRunStore
import com.finaxis.platform.lending.application.interest.LoanInterestScope
import com.finaxis.platform.lending.domain.LoanMovementType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val RUNNING = "RUNNING"
private const val POSTED = "POSTED"

/** `loan_accrual_run` (`V144`); every statement names the tenant. */
@Component
class JooqLoanInterestRunStore(
    private val dsl: DSLContext,
) : LoanInterestRunStore {
    override fun scopes(organisationId: UUID): List<LoanInterestScope> =
        dsl
            .selectDistinct(
                LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID,
                LOAN_ACCOUNT.BRANCH_ID,
                LOAN_ACCOUNT.CURRENCY_CODE,
            ).from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(balanceOfLoan())
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(running().or(notCounted()).or(stopped()))
            .orderBy(LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID, LOAN_ACCOUNT.BRANCH_ID)
            .fetch {
                LoanInterestScope(
                    organisationId = organisationId,
                    productVersionId = checkNotNull(it.value1()),
                    branchId = checkNotNull(it.value2()),
                    currencyCode = checkNotNull(it.value3()),
                )
            }

    /** The loan's scope has a day that a job did not finish. */
    private fun stopped(): Condition =
        DSL.exists(
            dsl
                .selectOne()
                .from(LOAN_ACCRUAL_RUN)
                .where(LOAN_ACCRUAL_RUN.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                .and(
                    LOAN_ACCRUAL_RUN.LOAN_PRODUCT_VERSION_ID
                        .eq(LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID),
                ).and(LOAN_ACCRUAL_RUN.BRANCH_ID.eq(LOAN_ACCOUNT.BRANCH_ID))
                .and(LOAN_ACCRUAL_RUN.STATUS.eq(RUNNING)),
        )

    override fun nextDay(scope: LoanInterestScope): LocalDate? =
        newest(scope, DSL.noCondition())
            ?.let { if (it.running) it.accruedOn else it.accruedOn.plusDays(1) }
            ?: dsl
                .select(DSL.min(firstDayOfLoan()))
                .from(LOAN_ACCOUNT)
                .join(LOAN_BALANCE)
                .on(balanceOfLoan())
                .where(loansOf(scope))
                .and(running().or(notCounted()))
                .fetchSingle()
                .value1()

    /**
     * An act may have worked out days of a loan that no run counted: from its payout on or, for a
     * loan of the old books, from the day after its opening on.
     */
    private fun firstDayOfLoan() =
        DSL
            .`when`(notCounted(), DSL.coalesce(dayAfterOpening(), LOAN_ACCOUNT.DISBURSED_ON))
            .otherwise(DSL.coalesce(LOAN_BALANCE.ACCRUED_TO.plus(1), LOAN_ACCOUNT.DISBURSED_ON))

    private fun dayAfterOpening() =
        DSL.field(
            dsl
                .select(LOAN_MOVEMENT.VALUE_DATE.plus(1))
                .from(LOAN_MOVEMENT)
                .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
                .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq(LoanMovementType.OPENING.name)),
        )

    override fun start(
        scope: LoanInterestScope,
        day: LocalDate,
    ): LoanInterestRun {
        val carriedIn =
            DSL.coalesce(
                DSL.field(
                    dsl
                        .select(LOAN_ACCRUAL_RUN.CARRIED_OUT)
                        .from(LOAN_ACCRUAL_RUN)
                        .where(runsOf(scope))
                        .and(LOAN_ACCRUAL_RUN.ACCRUED_ON.lt(day))
                        .orderBy(LOAN_ACCRUAL_RUN.ACCRUED_ON.desc())
                        .limit(1),
                ),
                BigDecimal.ZERO,
            )
        dsl
            .insertInto(LOAN_ACCRUAL_RUN)
            .set(LOAN_ACCRUAL_RUN.ORGANISATION_ID, scope.organisationId)
            .set(LOAN_ACCRUAL_RUN.LOAN_PRODUCT_VERSION_ID, scope.productVersionId)
            .set(LOAN_ACCRUAL_RUN.BRANCH_ID, scope.branchId)
            .set(LOAN_ACCRUAL_RUN.ACCRUED_ON, day)
            .set(LOAN_ACCRUAL_RUN.STATUS, RUNNING)
            .set(LOAN_ACCRUAL_RUN.CARRIED_IN, carriedIn)
            .set(LOAN_ACCRUAL_RUN.CREATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_ACCRUAL_RUN.CREATED_BY, SystemActor.ID)
            .set(LOAN_ACCRUAL_RUN.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_ACCRUAL_RUN.UPDATED_BY, SystemActor.ID)
            .onConflictDoNothing()
            .execute()
        return checkNotNull(newest(scope, LOAN_ACCRUAL_RUN.ACCRUED_ON.eq(day)))
    }

    override fun lock(run: LoanInterestRun): LoanInterestRun =
        dsl
            .selectFrom(LOAN_ACCRUAL_RUN)
            .where(row(run))
            .forUpdate()
            .fetchSingle { it.toRun(run.scope) }

    override fun nextToAccrue(
        run: LoanInterestRun,
        limit: Int,
    ): List<UUID> =
        dsl
            .select(LOAN_ACCOUNT.ID)
            .from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(balanceOfLoan())
            .where(loansOf(run.scope))
            .and(run.lastLoanId?.let(LOAN_ACCOUNT.ID::gt) ?: DSL.noCondition())
            .and(LOAN_ACCOUNT.DISBURSED_ON.le(run.accruedOn))
            .and(
                notCounted().or(
                    running().and(
                        LOAN_BALANCE.ACCRUED_TO.isNull
                            .or(LOAN_BALANCE.ACCRUED_TO.lt(run.accruedOn)),
                    ),
                ),
            ).orderBy(LOAN_ACCOUNT.ID)
            .limit(limit)
            .fetch { checkNotNull(it.value1()) }

    override fun advance(
        run: LoanInterestRun,
        loans: Int,
        lastLoanId: UUID,
        total: BigDecimal,
    ) {
        update(run)
            .set(LOAN_ACCRUAL_RUN.LAST_LOAN_ID, lastLoanId)
            .set(LOAN_ACCRUAL_RUN.LOANS, LOAN_ACCRUAL_RUN.LOANS.plus(loans))
            .set(LOAN_ACCRUAL_RUN.TOTAL_ACCRUED, LOAN_ACCRUAL_RUN.TOTAL_ACCRUED.plus(total))
            .where(row(run))
            .execute()
    }

    override fun finish(
        run: LoanInterestRun,
        carriedOut: BigDecimal,
        journalEntryId: UUID?,
    ) {
        update(run)
            .set(LOAN_ACCRUAL_RUN.STATUS, POSTED)
            .set(LOAN_ACCRUAL_RUN.CARRIED_OUT, carriedOut)
            .set(LOAN_ACCRUAL_RUN.JOURNAL_ENTRY_ID, journalEntryId)
            .where(row(run))
            .execute()
    }

    private fun notCounted(): Condition = LOAN_BALANCE.ACCRUED_AHEAD.ne(BigDecimal.ZERO)

    private fun newest(
        scope: LoanInterestScope,
        condition: Condition,
    ): LoanInterestRun? =
        dsl
            .selectFrom(LOAN_ACCRUAL_RUN)
            .where(runsOf(scope))
            .and(condition)
            .orderBy(LOAN_ACCRUAL_RUN.ACCRUED_ON.desc())
            .limit(1)
            .fetchOne { it.toRun(scope) }

    private fun update(run: LoanInterestRun) =
        dsl
            .update(LOAN_ACCRUAL_RUN)
            .set(LOAN_ACCRUAL_RUN.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_ACCRUAL_RUN.UPDATED_BY, SystemActor.ID)
            .set(LOAN_ACCRUAL_RUN.ROW_VERSION, LOAN_ACCRUAL_RUN.ROW_VERSION.plus(1))
            .also { check(run.running) { "The run has ended." } }

    private fun row(run: LoanInterestRun): Condition =
        LOAN_ACCRUAL_RUN.ORGANISATION_ID
            .eq(run.scope.organisationId)
            .and(LOAN_ACCRUAL_RUN.ID.eq(run.id))

    private fun runsOf(scope: LoanInterestScope): Condition =
        LOAN_ACCRUAL_RUN.ORGANISATION_ID
            .eq(scope.organisationId)
            .and(LOAN_ACCRUAL_RUN.LOAN_PRODUCT_VERSION_ID.eq(scope.productVersionId))
            .and(LOAN_ACCRUAL_RUN.BRANCH_ID.eq(scope.branchId))

    private fun LoanAccrualRunRecord.toRun(scope: LoanInterestScope) =
        LoanInterestRun(
            id = checkNotNull(id),
            scope = scope,
            accruedOn = checkNotNull(accruedOn),
            running = status == RUNNING,
            lastLoanId = lastLoanId,
            totalAccrued = checkNotNull(totalAccrued),
            carriedIn = checkNotNull(carriedIn),
        )
}
