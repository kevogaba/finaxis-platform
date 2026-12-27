package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.DividendPayoutStore
import com.finaxis.platform.shares.application.dividend.DividendPurchase
import com.finaxis.platform.shares.application.dividend.DividendReturnStore
import com.finaxis.platform.shares.application.dividend.DividendRouteStore
import com.finaxis.platform.shares.application.dividend.DividendToPay
import com.finaxis.platform.shares.domain.DividendAllocationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareClass
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** The payout columns of `dividend_allocation` and `share_account`; tenant-scoped throughout. */
@Component
class JooqDividendPayoutStore(
    private val dsl: DSLContext,
) : DividendPayoutStore,
    DividendReturnStore,
    DividendRouteStore {
    override fun owed(
        declaration: DividendDeclaration,
        after: UUID?,
        limit: Int,
    ): List<DividendToPay> =
        owedWhere(declaration, after?.let(DIVIDEND_ALLOCATION.ID::gt) ?: DSL.noCondition(), limit)

    override fun owed(
        declaration: DividendDeclaration,
        id: UUID,
    ): DividendToPay? = owedWhere(declaration, DIVIDEND_ALLOCATION.ID.eq(id), 1).singleOrNull()

    private fun owedWhere(
        declaration: DividendDeclaration,
        condition: Condition,
        limit: Int,
    ): List<DividendToPay> =
        dsl
            .select(
                DIVIDEND_ALLOCATION.ID,
                DIVIDEND_ALLOCATION.JOURNAL_ENTRY_ID,
                unpaidShares,
                arrearsProduct,
                DIVIDEND_ALLOCATION.NET,
                SHARE_ACCOUNT.ID,
                SHARE_ACCOUNT.MEMBER_ID,
                SHARE_ACCOUNT.BRANCH_ID,
                SHARE_ACCOUNT.DIVIDEND_PAYOUT_ROUTE,
                SHARE_PRODUCT.ID,
                SHARE_PRODUCT.CURRENCY_CODE,
                DIVIDEND_ALLOCATION.ROW_VERSION,
            ).from(DIVIDEND_ALLOCATION)
            .join(SHARE_ACCOUNT)
            .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(DIVIDEND_ALLOCATION.ORGANISATION_ID))
            .and(SHARE_ACCOUNT.ID.eq(DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID))
            .join(SHARE_PRODUCT)
            .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
            .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
            .where(dividendStillOwed(declaration))
            .and(condition)
            .orderBy(DIVIDEND_ALLOCATION.ID)
            .limit(limit)
            .fetch {
                DividendToPay(
                    allocationId = checkNotNull(it[DIVIDEND_ALLOCATION.ID]),
                    memberId = checkNotNull(it[SHARE_ACCOUNT.MEMBER_ID]),
                    shareAccountId = checkNotNull(it[SHARE_ACCOUNT.ID]),
                    shareProductId = checkNotNull(it[SHARE_PRODUCT.ID]),
                    branchId = checkNotNull(it[SHARE_ACCOUNT.BRANCH_ID]),
                    currencyCode = checkNotNull(it[SHARE_PRODUCT.CURRENCY_CODE]),
                    journalEntryId = checkNotNull(it[DIVIDEND_ALLOCATION.JOURNAL_ENTRY_ID]),
                    arrearsToShares = checkNotNull(it[unpaidShares]),
                    arrearsProductId = it[arrearsProduct],
                    net = checkNotNull(it[DIVIDEND_ALLOCATION.NET]),
                    chosenRoute =
                        it[SHARE_ACCOUNT.DIVIDEND_PAYOUT_ROUTE]?.let(DividendPayoutRoute::valueOf),
                    rowVersion = checkNotNull(it[DIVIDEND_ALLOCATION.ROW_VERSION]),
                )
            }

    override fun purchases(
        declaration: DividendDeclaration,
        default: DividendPayoutRoute,
    ): Set<DividendPurchase> {
        val reinvested =
            DSL
                .coalesce(SHARE_ACCOUNT.DIVIDEND_PAYOUT_ROUTE, default.name)
                .eq(DividendPayoutRoute.REINVEST.name)
        return bought(declaration, arrearsProduct, unpaidShares.gt(BigDecimal.ZERO)) +
            bought(
                declaration,
                SHARE_PRODUCT.ID,
                DIVIDEND_ALLOCATION.NET.gt(BigDecimal.ZERO).and(reinvested),
            )
    }

    private fun bought(
        declaration: DividendDeclaration,
        product: Field<UUID?>,
        condition: Condition,
    ): Set<DividendPurchase> =
        dsl
            .selectDistinct(DIVIDEND_ALLOCATION.JOURNAL_ENTRY_ID, product)
            .from(DIVIDEND_ALLOCATION)
            .join(SHARE_ACCOUNT)
            .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(DIVIDEND_ALLOCATION.ORGANISATION_ID))
            .and(SHARE_ACCOUNT.ID.eq(DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID))
            .join(SHARE_PRODUCT)
            .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
            .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
            .where(dividendStillOwed(declaration))
            .and(condition)
            .fetch { DividendPurchase(checkNotNull(it.value1()), it.value2()) }
            .toSet()

    override fun routed(
        declaration: DividendDeclaration,
        id: UUID,
        route: DividendPayoutRoute,
        actorId: UUID,
    ) {
        val written =
            dsl
                .update(DIVIDEND_ALLOCATION)
                .set(DIVIDEND_ALLOCATION.STATUS, DividendAllocationStatus.ROUTED.name)
                .set(DIVIDEND_ALLOCATION.PAYOUT_ROUTE, route.name)
                .set(DIVIDEND_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(DIVIDEND_ALLOCATION.UPDATED_BY, actorId)
                .set(DIVIDEND_ALLOCATION.ROW_VERSION, DIVIDEND_ALLOCATION.ROW_VERSION.plus(1))
                .where(dividendStillOwed(declaration))
                .and(DIVIDEND_ALLOCATION.ID.eq(id))
                .execute()
        check(written == 1) { "The allocation was not paid out." }
    }

    override fun returned(
        organisationId: UUID,
        allocationId: UUID,
        from: DividendPayoutRoute,
        actorId: UUID,
    ) {
        val written =
            dsl
                .update(DIVIDEND_ALLOCATION)
                .set(DIVIDEND_ALLOCATION.PAYOUT_ROUTE, DividendPayoutRoute.PAYABLE.name)
                .set(DIVIDEND_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(DIVIDEND_ALLOCATION.UPDATED_BY, actorId)
                .set(DIVIDEND_ALLOCATION.ROW_VERSION, DIVIDEND_ALLOCATION.ROW_VERSION.plus(1))
                .where(DIVIDEND_ALLOCATION.ORGANISATION_ID.eq(organisationId))
                .and(DIVIDEND_ALLOCATION.ID.eq(allocationId))
                .and(DIVIDEND_ALLOCATION.STATUS.eq(DividendAllocationStatus.ROUTED.name))
                .and(DIVIDEND_ALLOCATION.PAYOUT_ROUTE.eq(from.name))
                .execute()
        check(written == 1) { "The dividend was not on its way to the member." }
    }

    override fun choose(
        organisationId: UUID,
        shareAccountId: UUID,
        route: DividendPayoutRoute?,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(SHARE_ACCOUNT)
            .set(SHARE_ACCOUNT.DIVIDEND_PAYOUT_ROUTE, route?.name)
            .set(SHARE_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(SHARE_ACCOUNT.UPDATED_BY, actorId)
            .set(SHARE_ACCOUNT.ROW_VERSION, SHARE_ACCOUNT.ROW_VERSION.plus(1))
            .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_ACCOUNT.ID.eq(shareAccountId))
            .and(SHARE_ACCOUNT.STATUS.eq(ShareAccountStatus.OPEN.name))
            .execute() == 1

    private companion object {
        val OTHER = SHARE_ACCOUNT.`as`("other_account")
        val OTHER_PRODUCT = SHARE_PRODUCT.`as`("other_product")

        /** What unpaid shares still take; an allocation that was routed has paid them. */
        val unpaidShares: Field<BigDecimal?> =
            DSL
                .`when`(
                    DIVIDEND_ALLOCATION.STATUS.eq(DividendAllocationStatus.POSTED.name),
                    DIVIDEND_ALLOCATION.ARREARS_TO_SHARES,
                ).otherwise(BigDecimal.ZERO)

        /**
         * The compulsory product unpaid shares are bought of: the one that earned the dividend, or
         * that of the oldest open compulsory account the member has.
         */
        val arrearsProduct: Field<UUID?> =
            DSL
                .`when`(
                    SHARE_PRODUCT.SHARE_CLASS.eq(ShareClass.COMPULSORY.name),
                    SHARE_PRODUCT.ID,
                ).otherwise(
                    DSL.field(
                        DSL
                            .select(OTHER.SHARE_PRODUCT_ID)
                            .from(OTHER)
                            .join(OTHER_PRODUCT)
                            .on(OTHER_PRODUCT.ORGANISATION_ID.eq(OTHER.ORGANISATION_ID))
                            .and(OTHER_PRODUCT.ID.eq(OTHER.SHARE_PRODUCT_ID))
                            .where(OTHER.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                            .and(OTHER.MEMBER_ID.eq(SHARE_ACCOUNT.MEMBER_ID))
                            .and(OTHER.STATUS.eq(ShareAccountStatus.OPEN.name))
                            .and(OTHER_PRODUCT.SHARE_CLASS.eq(ShareClass.COMPULSORY.name))
                            .orderBy(OTHER.OPENED_ON, OTHER.ID)
                            .limit(1),
                    ),
                )
    }
}

/**
 * The posted allocations of the counting run of [declaration] that are owed something: those of
 * which nothing was paid, and those whose unpaid shares were paid while the rest stayed payable.
 */
internal fun dividendStillOwed(declaration: DividendDeclaration): Condition {
    val status = DIVIDEND_ALLOCATION.STATUS
    val untouched =
        status
            .eq(DividendAllocationStatus.POSTED.name)
            .and(
                DIVIDEND_ALLOCATION.NET
                    .gt(BigDecimal.ZERO)
                    .or(DIVIDEND_ALLOCATION.ARREARS_TO_SHARES.gt(BigDecimal.ZERO)),
            )
    val rest =
        status
            .eq(DividendAllocationStatus.ROUTED.name)
            .and(DIVIDEND_ALLOCATION.PAYOUT_ROUTE.eq(DividendPayoutRoute.PAYABLE.name))
    return DIVIDEND_ALLOCATION.ORGANISATION_ID
        .eq(declaration.organisationId)
        .and(DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID.eq(declaration.id))
        .and(DIVIDEND_ALLOCATION.COMPUTATION_RUN.eq(declaration.computationRun))
        .and(untouched.or(rest))
}
