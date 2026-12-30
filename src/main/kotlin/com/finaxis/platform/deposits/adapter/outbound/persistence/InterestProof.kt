package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import com.finaxis.platform.jooq.tables.references.INTEREST_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import com.finaxis.platform.jooq.tables.references.REBATE_PAYMENT_RETURN
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Proves the interest accounts have earned and not been paid against the control account for
 * interest payable (#592, ADR 0068 D2, N5). What the ledger owes is what the days posted, whole
 * minor units each, moved by what movements paid out or an opening brought in, less what members
 * gave up who ended a term early; the fractions the
 * days carry on are on no account of the ledger. Interest declared for a year (N6) is owed from the
 * day it was posted until it is withheld as tax or paid; a payment that came back counts from its
 * day until the day it was taken back. [positionViolations] compares what is kept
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
        val forfeited = forfeited(query)
        val (declared, shares) = declared(query)
        val positions = posted.value2().toLong() + moved.value2() + shares
        // The scope has no positions.
        if (positions == 0L) return null
        return SubledgerAggregate(
            balance =
                (posted.value1() ?: BigDecimal.ZERO)
                    .plus(moved.value1() ?: BigDecimal.ZERO)
                    .minus(forfeited)
                    .plus(declared)
                    .negate(),
            currencyCode = query.currencyCode,
            positionCount = positions,
        )
    }

    /** What members gave up who ended a term early, up to and with the day. */
    private fun forfeited(query: SubledgerProofQuery): BigDecimal =
        dsl
            .select(DSL.sum(DEPOSIT_TERM.FORFEITED_INTEREST))
            .from(DEPOSIT_TERM)
            .join(DEPOSIT_ACCOUNT)
            .on(accountOfTerm())
            .join(DEPOSIT_PRODUCT)
            .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
            .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
            .where(DEPOSIT_TERM.ORGANISATION_ID.eq(query.organisationId))
            .and(DEPOSIT_TERM.ENDED_ON.le(query.asOfDate))
            .and(DEPOSIT_PRODUCT.CURRENCY_CODE.eq(query.currencyCode))
            .and(query.branchId?.let(DEPOSIT_ACCOUNT.BRANCH_ID::eq) ?: DSL.noCondition())
            .fetchSingle()
            .value1() ?: BigDecimal.ZERO

    /** What declared interest still owed at the end of the day, and to how many shares of it. */
    private fun declared(query: SubledgerProofQuery): Pair<BigDecimal, Int> {
        val share = REBATE_ALLOCATION

        fun until(
            day: Field<LocalDate?>,
            amount: Field<BigDecimal?>,
        ) = DSL.`when`(day.le(query.asOfDate), amount).otherwise(BigDecimal.ZERO)

        return dsl
            .select(
                DSL.sum(
                    share.GROSS
                        .minus(until(share.TAXED_ON, share.WITHHOLDING_TAX))
                        .minus(until(share.PAID_ON, share.NET))
                        .minus(
                            DSL
                                .`when`(DSL.exists(paidThen(query.asOfDate)), share.NET)
                                .otherwise(BigDecimal.ZERO),
                        ),
                ),
                DSL.count(),
            ).from(share)
            .join(REBATE_DECLARATION)
            .on(REBATE_DECLARATION.ORGANISATION_ID.eq(share.ORGANISATION_ID))
            .and(REBATE_DECLARATION.ID.eq(share.REBATE_DECLARATION_ID))
            .join(DEPOSIT_ACCOUNT)
            .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(share.ORGANISATION_ID))
            .and(DEPOSIT_ACCOUNT.ID.eq(share.DEPOSIT_ACCOUNT_ID))
            .join(DEPOSIT_PRODUCT)
            .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(REBATE_DECLARATION.ORGANISATION_ID))
            .and(DEPOSIT_PRODUCT.ID.eq(REBATE_DECLARATION.DEPOSIT_PRODUCT_ID))
            .where(share.ORGANISATION_ID.eq(query.organisationId))
            .and(share.POSTED_ON.le(query.asOfDate))
            .and(
                REBATE_DECLARATION.REVERSED_ON.isNull
                    .or(REBATE_DECLARATION.REVERSED_ON.gt(query.asOfDate)),
            ).and(DEPOSIT_PRODUCT.CURRENCY_CODE.eq(query.currencyCode))
            .and(query.branchId?.let(DEPOSIT_ACCOUNT.BRANCH_ID::eq) ?: DSL.noCondition())
            .fetchSingle()
            .let { (it.value1() ?: BigDecimal.ZERO) to it.value2() }
    }

    /** A payment of the share that was out on [day] and came back later. */
    private fun paidThen(day: LocalDate) =
        dsl
            .selectOne()
            .from(REBATE_PAYMENT_RETURN)
            .where(REBATE_PAYMENT_RETURN.ORGANISATION_ID.eq(REBATE_ALLOCATION.ORGANISATION_ID))
            .and(REBATE_PAYMENT_RETURN.REBATE_ALLOCATION_ID.eq(REBATE_ALLOCATION.ID))
            .and(REBATE_PAYMENT_RETURN.PAID_ON.le(day))
            .and(REBATE_PAYMENT_RETURN.RETURNED_ON.gt(day))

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
                    ).unionAll(
                        dsl
                            .select(
                                DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID,
                                DEPOSIT_ACCOUNT.BRANCH_ID,
                                DEPOSIT_TERM.FORFEITED_INTEREST,
                            ).from(DEPOSIT_TERM)
                            .join(DEPOSIT_ACCOUNT)
                            .on(accountOfTerm())
                            .where(DEPOSIT_TERM.ORGANISATION_ID.eq(organisationId))
                            .and(DEPOSIT_TERM.FORFEITED_INTEREST.isNotNull),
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

    private fun accountOfTerm(): Condition =
        DEPOSIT_ACCOUNT.ORGANISATION_ID
            .eq(DEPOSIT_TERM.ORGANISATION_ID)
            .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID))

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
