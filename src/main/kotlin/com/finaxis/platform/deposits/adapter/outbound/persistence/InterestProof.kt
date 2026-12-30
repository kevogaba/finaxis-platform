package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.INTEREST_ACCRUAL_RUN
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * Proves the interest accounts have earned and not been paid against the control account for
 * interest payable (#592, ADR 0068 D2, N5). What the ledger owes is what the days posted, whole
 * minor units each, moved by what movements paid out or an opening brought in; the fractions the
 * days carry on are on no account of the ledger. [positionViolations] compares what is kept
 * beside the balances with the days themselves, fractions included.
 */
@Component
class InterestProof(
    private val dsl: DSLContext,
) : SubledgerProofProvider {
    override val providerName = "savings-interest"

    override fun supports(kind: ControlSubledgerKind) =
        kind == ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? {
        val run = INTEREST_ACCRUAL_RUN
        val posted =
            dsl
                .select(
                    DSL.sum(run.CARRIED_IN.plus(run.TOTAL_ACCRUED).minus(run.CARRIED_OUT)),
                    DSL.count(),
                ).from(run)
                .join(DEPOSIT_PRODUCT)
                .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(run.ORGANISATION_ID))
                .and(DEPOSIT_PRODUCT.ID.eq(run.DEPOSIT_PRODUCT_ID))
                .where(run.ORGANISATION_ID.eq(query.organisationId))
                // A day still being worked out has posted nothing.
                .and(run.CARRIED_OUT.isNotNull)
                .and(run.ACCRUED_ON.le(query.asOfDate))
                .and(DEPOSIT_PRODUCT.CURRENCY_CODE.eq(query.currencyCode))
                .and(query.branchId?.let(run.BRANCH_ID::eq) ?: DSL.noCondition())
                .fetchSingle()
        val moved =
            dsl
                .select(DSL.sum(DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE), DSL.count())
                .from(DEPOSIT_MOVEMENT)
                .join(DEPOSIT_ACCOUNT)
                .on(accountOfMovement())
                .join(DEPOSIT_PRODUCT)
                .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
                .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(query.organisationId))
                .and(DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE.isNotNull)
                .and(DEPOSIT_MOVEMENT.VALUE_DATE.le(query.asOfDate))
                .and(DEPOSIT_PRODUCT.CURRENCY_CODE.eq(query.currencyCode))
                .and(query.branchId?.let(DEPOSIT_ACCOUNT.BRANCH_ID::eq) ?: DSL.noCondition())
                .fetchSingle()
        // The scope has no positions.
        if (posted.value2() + moved.value2() == 0) return null
        return SubledgerAggregate(
            balance =
                (posted.value1() ?: BigDecimal.ZERO)
                    .plus(moved.value1() ?: BigDecimal.ZERO)
                    .negate(),
            currencyCode = query.currencyCode,
            positionCount = posted.value2().toLong() + moved.value2(),
        )
    }

    /**
     * Products and branches whose accounts are not owed what their days earned and their movements
     * moved, and those with a day left out between their first and their last.
     */
    override fun positionViolations(organisationId: UUID): Int =
        dsl.fetchCount(wrongScopes(organisationId)) + dsl.fetchCount(brokenDays(organisationId))

    private fun wrongScopes(organisationId: UUID) =
        dsl
            .select(PRODUCT, BRANCH)
            .from(
                dsl
                    .select(
                        DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.`as`(PRODUCT),
                        DEPOSIT_ACCOUNT.BRANCH_ID.`as`(BRANCH),
                        DEPOSIT_BALANCE.ACCRUED_INTEREST.`as`(DIFFERENCE),
                    ).from(DEPOSIT_ACCOUNT)
                    .join(DEPOSIT_BALANCE)
                    .on(balanceOfAccount())
                    .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                    .unionAll(
                        dsl
                            .select(
                                INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID,
                                INTEREST_ACCRUAL_RUN.BRANCH_ID,
                                INTEREST_ACCRUAL_RUN.TOTAL_ACCRUED.neg(),
                            ).from(INTEREST_ACCRUAL_RUN)
                            .where(INTEREST_ACCRUAL_RUN.ORGANISATION_ID.eq(organisationId)),
                    ).unionAll(
                        dsl
                            .select(
                                DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID,
                                DEPOSIT_ACCOUNT.BRANCH_ID,
                                DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE.neg(),
                            ).from(DEPOSIT_MOVEMENT)
                            .join(DEPOSIT_ACCOUNT)
                            .on(accountOfMovement())
                            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(organisationId))
                            .and(DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE.isNotNull),
                    ),
            ).groupBy(PRODUCT, BRANCH)
            .having(DSL.sum(DIFFERENCE).ne(BigDecimal.ZERO))

    private fun brokenDays(organisationId: UUID) =
        dsl
            .select(INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID, INTEREST_ACCRUAL_RUN.BRANCH_ID)
            .from(INTEREST_ACCRUAL_RUN)
            .where(INTEREST_ACCRUAL_RUN.ORGANISATION_ID.eq(organisationId))
            .groupBy(INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID, INTEREST_ACCRUAL_RUN.BRANCH_ID)
            .having(
                DSL.count().ne(
                    DSL
                        .localDateDiff(
                            DSL.max(INTEREST_ACCRUAL_RUN.ACCRUED_ON),
                            DSL.min(INTEREST_ACCRUAL_RUN.ACCRUED_ON),
                        ).plus(1),
                ),
            )

    private fun accountOfMovement(): Condition =
        DEPOSIT_ACCOUNT.ORGANISATION_ID
            .eq(DEPOSIT_MOVEMENT.ORGANISATION_ID)
            .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID))

    private companion object {
        val PRODUCT = DSL.field(DSL.name("product_id"), SQLDataType.UUID)
        val BRANCH = DSL.field(DSL.name("branch_id"), SQLDataType.UUID)
        val DIFFERENCE = DSL.field(DSL.name("difference"), SQLDataType.NUMERIC(23, 6))
    }
}
