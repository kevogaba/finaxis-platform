package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.interest.AccruedBatch
import com.finaxis.platform.deposits.application.interest.InterestRun
import com.finaxis.platform.deposits.application.interest.InterestRunStore
import com.finaxis.platform.deposits.application.interest.InterestScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.InterestRunStatus
import com.finaxis.platform.jooq.tables.records.InterestAccrualRunRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.INTEREST_ACCRUAL_RUN
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `interest_accrual_run` (`V130`); every statement names the tenant. */
@Component
class JooqInterestRunStore(
    private val dsl: DSLContext,
) : InterestRunStore {
    override fun scopes(
        organisationId: UUID,
        types: Set<DepositProductType>,
    ): List<InterestScope> =
        dsl
            .selectDistinct(
                DEPOSIT_PRODUCT.ID,
                DEPOSIT_ACCOUNT.BRANCH_ID,
                DEPOSIT_PRODUCT.DEPOSIT_FAMILY,
                DEPOSIT_PRODUCT.PRODUCT_TYPE,
                DEPOSIT_PRODUCT.CURRENCY_CODE,
            ).from(DEPOSIT_PRODUCT)
            .join(DEPOSIT_ACCOUNT)
            .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_PRODUCT.ORGANISATION_ID))
            .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(DEPOSIT_PRODUCT.ID))
            .where(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_PRODUCT.PRODUCT_TYPE.`in`(types.map { it.name }))
            .and(notClosed())
            .orderBy(DEPOSIT_PRODUCT.ID, DEPOSIT_ACCOUNT.BRANCH_ID)
            .fetch {
                InterestScope(
                    organisationId = organisationId,
                    productId = checkNotNull(it.value1()),
                    branchId = checkNotNull(it.value2()),
                    family = DepositFamily.valueOf(checkNotNull(it.value3())),
                    productType = DepositProductType.valueOf(checkNotNull(it.value4())),
                    currencyCode = checkNotNull(it.value5()),
                )
            }

    override fun nextDay(scope: InterestScope): LocalDate? =
        newest(scope, DSL.noCondition())
            ?.let {
                if (it.status == InterestRunStatus.RUNNING) {
                    it.accruedOn
                } else {
                    it.accruedOn.plusDays(1)
                }
            }
            ?: dsl
                .select(DSL.min(nextDayOfAccount()))
                .from(DEPOSIT_ACCOUNT)
                .join(DEPOSIT_BALANCE)
                .on(balanceOfAccount())
                .where(accountsOf(scope))
                .and(notClosed())
                .fetchSingle()
                .value1()

    override fun start(
        scope: InterestScope,
        day: LocalDate,
    ): InterestRun {
        val carriedIn =
            DSL.coalesce(
                DSL.field(
                    dsl
                        .select(INTEREST_ACCRUAL_RUN.CARRIED_OUT)
                        .from(INTEREST_ACCRUAL_RUN)
                        .where(runsOf(scope))
                        .and(INTEREST_ACCRUAL_RUN.ACCRUED_ON.lt(day))
                        .orderBy(INTEREST_ACCRUAL_RUN.ACCRUED_ON.desc())
                        .limit(1),
                ),
                BigDecimal.ZERO,
            )
        dsl
            .insertInto(INTEREST_ACCRUAL_RUN)
            .set(INTEREST_ACCRUAL_RUN.ORGANISATION_ID, scope.organisationId)
            .set(INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID, scope.productId)
            .set(INTEREST_ACCRUAL_RUN.BRANCH_ID, scope.branchId)
            .set(INTEREST_ACCRUAL_RUN.ACCRUED_ON, day)
            .set(INTEREST_ACCRUAL_RUN.STATUS, InterestRunStatus.RUNNING.name)
            .set(INTEREST_ACCRUAL_RUN.CARRIED_IN, carriedIn)
            .set(INTEREST_ACCRUAL_RUN.CREATED_AT, DSL.currentOffsetDateTime())
            .set(INTEREST_ACCRUAL_RUN.CREATED_BY, SystemActor.ID)
            .set(INTEREST_ACCRUAL_RUN.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(INTEREST_ACCRUAL_RUN.UPDATED_BY, SystemActor.ID)
            .onConflictDoNothing()
            .execute()
        return checkNotNull(newest(scope, INTEREST_ACCRUAL_RUN.ACCRUED_ON.eq(day)))
    }

    override fun lock(run: InterestRun): InterestRun =
        dsl
            .selectFrom(INTEREST_ACCRUAL_RUN)
            .where(row(run))
            .forUpdate()
            .fetchSingle { it.toRun(run.scope) }

    override fun advance(
        run: InterestRun,
        batch: AccruedBatch,
        lastAccountId: UUID,
    ) {
        update(run)
            .set(INTEREST_ACCRUAL_RUN.LAST_ACCOUNT_ID, lastAccountId)
            .set(
                INTEREST_ACCRUAL_RUN.ACCOUNTS,
                INTEREST_ACCRUAL_RUN.ACCOUNTS.plus(batch.accrued.size),
            ).set(
                INTEREST_ACCRUAL_RUN.TOTAL_ACCRUED,
                INTEREST_ACCRUAL_RUN.TOTAL_ACCRUED.plus(batch.total),
            ).set(
                INTEREST_ACCRUAL_RUN.NOT_TAKEN_BACK,
                INTEREST_ACCRUAL_RUN.NOT_TAKEN_BACK.plus(batch.notTakenBack),
            ).where(row(run))
            .execute()
    }

    override fun finish(
        run: InterestRun,
        status: InterestRunStatus,
        carriedOut: BigDecimal,
        journalEntryId: UUID?,
    ) {
        update(run)
            .set(INTEREST_ACCRUAL_RUN.STATUS, status.name)
            .set(INTEREST_ACCRUAL_RUN.CARRIED_OUT, carriedOut)
            .set(INTEREST_ACCRUAL_RUN.JOURNAL_ENTRY_ID, journalEntryId)
            .where(row(run))
            .execute()
    }

    override fun newestFinished(scope: InterestScope): InterestRun? =
        newest(scope, INTEREST_ACCRUAL_RUN.STATUS.ne(InterestRunStatus.RUNNING.name))

    override fun paymentDue(scope: InterestScope): InterestRun? =
        newest(scope, DSL.noCondition())
            ?.takeIf { it.status != InterestRunStatus.RUNNING }
            ?.takeIf { dsl.fetchExists(INTEREST_ACCRUAL_RUN, waiting(scope)) }

    override fun paid(scope: InterestScope): Int =
        dsl
            .update(INTEREST_ACCRUAL_RUN)
            .set(INTEREST_ACCRUAL_RUN.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(INTEREST_ACCRUAL_RUN.UPDATED_BY, SystemActor.ID)
            .set(INTEREST_ACCRUAL_RUN.ROW_VERSION, INTEREST_ACCRUAL_RUN.ROW_VERSION.plus(1))
            .set(INTEREST_ACCRUAL_RUN.STATUS, InterestRunStatus.PAID.name)
            .where(waiting(scope))
            .execute()

    private fun newest(
        scope: InterestScope,
        condition: Condition,
    ): InterestRun? =
        dsl
            .selectFrom(INTEREST_ACCRUAL_RUN)
            .where(runsOf(scope))
            .and(condition)
            .orderBy(INTEREST_ACCRUAL_RUN.ACCRUED_ON.desc())
            .limit(1)
            .fetchOne { it.toRun(scope) }

    private fun update(run: InterestRun) =
        dsl
            .update(INTEREST_ACCRUAL_RUN)
            .set(INTEREST_ACCRUAL_RUN.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(INTEREST_ACCRUAL_RUN.UPDATED_BY, SystemActor.ID)
            .set(INTEREST_ACCRUAL_RUN.ROW_VERSION, INTEREST_ACCRUAL_RUN.ROW_VERSION.plus(1))
            .also { check(run.status == InterestRunStatus.RUNNING) { "The run has ended." } }

    private fun row(run: InterestRun): Condition =
        INTEREST_ACCRUAL_RUN.ORGANISATION_ID
            .eq(run.scope.organisationId)
            .and(INTEREST_ACCRUAL_RUN.ID.eq(run.id))

    private fun runsOf(scope: InterestScope): Condition =
        INTEREST_ACCRUAL_RUN.ORGANISATION_ID
            .eq(scope.organisationId)
            .and(INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID.eq(scope.productId))
            .and(INTEREST_ACCRUAL_RUN.BRANCH_ID.eq(scope.branchId))

    private fun waiting(scope: InterestScope): Condition =
        runsOf(scope).and(INTEREST_ACCRUAL_RUN.STATUS.eq(InterestRunStatus.PAYMENT_DUE.name))

    private fun InterestAccrualRunRecord.toRun(scope: InterestScope) =
        InterestRun(
            id = checkNotNull(id),
            scope = scope,
            accruedOn = checkNotNull(accruedOn),
            status = InterestRunStatus.valueOf(checkNotNull(status)),
            lastAccountId = lastAccountId,
            totalAccrued = checkNotNull(totalAccrued),
            carriedIn = checkNotNull(carriedIn),
        )
}

/** The accounts of [scope]. */
internal fun accountsOf(scope: InterestScope): Condition =
    DEPOSIT_ACCOUNT.ORGANISATION_ID
        .eq(scope.organisationId)
        .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(scope.productId))
        .and(DEPOSIT_ACCOUNT.BRANCH_ID.eq(scope.branchId))

/** An account that still earns; a closed one was paid what it had earned. */
internal fun notClosed(): Condition = DEPOSIT_ACCOUNT.STATUS.ne(DepositAccountStatus.CLOSED.name)

/** Joins an account to its balance. */
internal fun balanceOfAccount(): Condition =
    DEPOSIT_BALANCE.ORGANISATION_ID
        .eq(DEPOSIT_ACCOUNT.ORGANISATION_ID)
        .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))

/** The first day an account has not earned for yet. */
internal fun nextDayOfAccount() =
    DSL.coalesce(DEPOSIT_BALANCE.ACCRUED_TO.plus(1), DEPOSIT_ACCOUNT.OPENED_ON)
