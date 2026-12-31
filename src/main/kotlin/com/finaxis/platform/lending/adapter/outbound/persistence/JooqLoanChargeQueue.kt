package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.application.interest.LoanChargeQueue
import com.finaxis.platform.lending.application.interest.LoanInterestScope
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Reads what fell due and is not charged (`V141`, `V144`); every statement names the tenant. */
@Component
class JooqLoanChargeQueue(
    private val dsl: DSLContext,
) : LoanChargeQueue {
    override fun nextChargeDate(
        scope: LoanInterestScope,
        day: LocalDate,
    ): LocalDate? =
        dsl
            .select(DSL.min(LOAN_SCHEDULE_LINE.DUE_ON))
            .from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(balanceOfLoan())
            .join(LOAN_SCHEDULE_LINE)
            .on(lineOfLoan())
            .where(loansOf(scope))
            .and(notCharged())
            .and(LOAN_SCHEDULE_LINE.DUE_ON.le(day))
            .fetchSingle()
            .value1()

    override fun nextToCharge(
        scope: LoanInterestScope,
        dueOn: LocalDate,
        limit: Int,
    ): List<UUID> =
        dsl
            .select(LOAN_ACCOUNT.ID)
            .from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(balanceOfLoan())
            .join(LOAN_SCHEDULE_LINE)
            .on(lineOfLoan())
            .where(loansOf(scope))
            .and(notCharged())
            .and(LOAN_SCHEDULE_LINE.DUE_ON.eq(dueOn))
            .orderBy(LOAN_ACCOUNT.ID)
            .limit(limit)
            .fetch { checkNotNull(it.value1()) }

    override fun nextToPenalise(
        scope: LoanInterestScope,
        day: LocalDate,
        limit: Int,
    ): List<UUID> =
        dsl
            .select(LOAN_ACCOUNT.ID)
            .from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(balanceOfLoan())
            .join(LOAN_PRODUCT_VERSION)
            .on(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
            .and(LOAN_PRODUCT_VERSION.ID.eq(LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID))
            .where(loansOf(scope))
            .and(running())
            .and(LOAN_PRODUCT_VERSION.PENALTY_RULE.isNotNull)
            .and(LOAN_BALANCE.PAST_DUE_SINCE.isNotNull)
            .and(DSL.coalesce(LOAN_BALANCE.PENALISED_TO, LOAN_ACCOUNT.DISBURSED_ON).lt(day))
            .orderBy(LOAN_ACCOUNT.ID)
            .limit(limit)
            .fetch { checkNotNull(it.value1()) }

    /** An instalment of the running schedule. */
    private fun lineOfLoan(): Condition =
        LOAN_SCHEDULE_LINE.ORGANISATION_ID
            .eq(LOAN_ACCOUNT.ORGANISATION_ID)
            .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
            .and(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(LOAN_ACCOUNT.SCHEDULE_VERSION))

    private fun notCharged(): Condition =
        running()
            .and(LOAN_SCHEDULE_LINE.FEES_DUE.gt(BigDecimal.ZERO))
            .and(
                LOAN_SCHEDULE_LINE.DUE_ON.gt(
                    DSL.coalesce(LOAN_BALANCE.FEES_CHARGED_TO, LOAN_ACCOUNT.DISBURSED_ON),
                ),
            )
}

/** A loan that is neither closed nor cancelled. */
internal fun running(): Condition = LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name)

/** Joins the balance of a loan. */
internal fun balanceOfLoan(): Condition =
    LOAN_BALANCE.ORGANISATION_ID
        .eq(LOAN_ACCOUNT.ORGANISATION_ID)
        .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))

/** The loans of [scope]. */
internal fun loansOf(scope: LoanInterestScope): Condition =
    LOAN_ACCOUNT.ORGANISATION_ID
        .eq(scope.organisationId)
        .and(LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID.eq(scope.productVersionId))
        .and(LOAN_ACCOUNT.BRANCH_ID.eq(scope.branchId))
