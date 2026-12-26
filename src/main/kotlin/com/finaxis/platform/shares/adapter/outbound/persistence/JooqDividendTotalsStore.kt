package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.DividendDivision
import com.finaxis.platform.shares.application.dividend.DividendPaid
import com.finaxis.platform.shares.application.dividend.DividendSum
import com.finaxis.platform.shares.application.dividend.DividendTotalsStore
import com.finaxis.platform.shares.domain.DividendAllocationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal

/** Sums over `dividend_allocation` (`V106`, `V108`); tenant-scoped throughout. */
@Component
class JooqDividendTotalsStore(
    private val dsl: DSLContext,
) : DividendTotalsStore {
    override fun split(
        declaration: DividendDeclaration,
        taxPercent: BigDecimal,
        minorUnit: Int,
    ): DividendDivision {
        // A product, not a division: exact in `numeric`, whose ROUND is half up above zero.
        val tax = DSL.round(DIVIDEND_ALLOCATION.GROSS.mul(taxPercent.movePointLeft(2)), minorUnit)
        val row =
            dsl
                .select(
                    DSL.count(),
                    DSL.sum(DIVIDEND_ALLOCATION.GROSS),
                    DSL.sum(tax),
                    DSL.sum(DIVIDEND_ALLOCATION.ARREARS_TO_SHARES),
                ).from(DIVIDEND_ALLOCATION)
                .where(earning(declaration))
                .fetchSingle()
        return DividendDivision(
            gross = DividendSum(row.value1().toLong(), row.value2() ?: BigDecimal.ZERO),
            withholdingTax = row.value3() ?: BigDecimal.ZERO,
            arrearsToShares = row.value4(),
        )
    }

    override fun paid(declaration: DividendDeclaration): DividendPaid {
        val net = DSL.sum(DIVIDEND_ALLOCATION.NET)
        val byRoute =
            dsl
                .select(DIVIDEND_ALLOCATION.PAYOUT_ROUTE, DSL.count(), net)
                .from(DIVIDEND_ALLOCATION)
                .where(earning(declaration))
                .and(DIVIDEND_ALLOCATION.STATUS.eq(DividendAllocationStatus.ROUTED.name))
                .and(DIVIDEND_ALLOCATION.PAYOUT_ROUTE.ne(DividendPayoutRoute.PAYABLE.name))
                .groupBy(DIVIDEND_ALLOCATION.PAYOUT_ROUTE)
                .fetch()
                .associate {
                    DividendPayoutRoute.valueOf(checkNotNull(it.value1())) to
                        DividendSum(it.value2().toLong(), it.value3())
                }
        // Unpaid shares are owed too, until the payout buys them.
        val unpaidShares =
            DSL
                .`when`(
                    DIVIDEND_ALLOCATION.STATUS.eq(DividendAllocationStatus.POSTED.name),
                    DIVIDEND_ALLOCATION.ARREARS_TO_SHARES,
                ).otherwise(BigDecimal.ZERO)
        val owed =
            dsl
                .select(DSL.count(), DSL.sum(DIVIDEND_ALLOCATION.NET.plus(unpaidShares)))
                .from(DIVIDEND_ALLOCATION)
                .where(dividendStillOwed(declaration))
                .fetchSingle()
        return DividendPaid(
            byRoute = byRoute,
            owed = DividendSum(owed.value1().toLong(), owed.value2() ?: BigDecimal.ZERO),
        )
    }

    /** The accounts of the run that counts that earn anything. */
    private fun earning(declaration: DividendDeclaration): Condition =
        DIVIDEND_ALLOCATION.ORGANISATION_ID
            .eq(declaration.organisationId)
            .and(DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID.eq(declaration.id))
            .and(DIVIDEND_ALLOCATION.COMPUTATION_RUN.eq(declaration.computationRun))
            .and(DIVIDEND_ALLOCATION.GROSS.gt(BigDecimal.ZERO))
}
