package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.dividend.DividendAllocation
import com.finaxis.platform.shares.application.dividend.DividendAllocationStore
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.HeldShares
import com.finaxis.platform.shares.application.dividend.NewDividendAllocation
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.DividendAllocationStatus
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.DividendSplit
import com.finaxis.platform.shares.domain.ShareMovementType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `dividend_allocation` (`V106`) and the balances it is worked out from; tenant-scoped. */
@Component
class JooqDividendAllocationStore(
    private val dsl: DSLContext,
) : DividendAllocationStore {
    override fun held(
        organisationId: UUID,
        productIds: Set<UUID>,
        dates: List<LocalDate>,
        afterAccountId: UUID?,
        limit: Int,
    ): List<HeldShares> {
        val accounts =
            dsl
                .select(
                    SHARE_ACCOUNT.ID,
                    SHARE_ACCOUNT.SHARE_PRODUCT_ID,
                    SHARE_PRODUCT.CURRENCY_CODE,
                ).from(SHARE_ACCOUNT)
                .join(SHARE_PRODUCT)
                .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SHARE_ACCOUNT.SHARE_PRODUCT_ID.`in`(productIds))
                .and(afterAccountId?.let(SHARE_ACCOUNT.ID::gt) ?: DSL.noCondition())
                .orderBy(SHARE_ACCOUNT.ID)
                .limit(limit)
                .fetch()
        val balances = balances(organisationId, accounts.map { checkNotNull(it.value1()) }, dates)
        return accounts.map {
            val id = checkNotNull(it.value1())
            val (sum, atEnd) = balances[id] ?: NOTHING
            HeldShares(id, checkNotNull(it.value2()), checkNotNull(it.value3()), sum, atEnd)
        }
    }

    /** For each account, its balances on [dates] added up, and the last of them. */
    private fun balances(
        organisationId: UUID,
        accountIds: List<UUID>,
        dates: List<LocalDate>,
    ): Map<UUID, Pair<BigDecimal, BigDecimal>> {
        // A movement counts once for each asked day it had happened by.
        val days =
            dates
                .map<LocalDate, Field<Int>> {
                    DSL.`when`(SHARE_MOVEMENT.VALUE_DATE.le(it), 1).otherwise(0)
                }.reduce { all, day -> all.plus(day) }
        return dsl
            .select(
                SHARE_MOVEMENT.SHARE_ACCOUNT_ID,
                DSL.sum(SHARE_MOVEMENT.AMOUNT.mul(days)),
                DSL.sum(SHARE_MOVEMENT.AMOUNT),
            ).from(SHARE_MOVEMENT)
            .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.`in`(accountIds))
            .and(SHARE_MOVEMENT.VALUE_DATE.le(dates.last()))
            .and(standing())
            .groupBy(SHARE_MOVEMENT.SHARE_ACCOUNT_ID)
            .fetch()
            .associate { checkNotNull(it.value1()) to (it.value2() to it.value3()) }
    }

    override fun openedAfter(
        organisationId: UUID,
        date: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            SHARE_MOVEMENT,
            SHARE_MOVEMENT.ORGANISATION_ID
                .eq(organisationId)
                .and(SHARE_MOVEMENT.MOVEMENT_TYPE.eq(ShareMovementType.OPENING.name))
                .and(SHARE_MOVEMENT.VALUE_DATE.gt(date))
                .and(standing()),
        )

    override fun insert(
        declaration: DividendDeclaration,
        allocations: List<NewDividendAllocation>,
    ) {
        if (allocations.isEmpty()) return
        val now = DSL.currentOffsetDateTime()
        val insert =
            dsl.insertInto(
                DIVIDEND_ALLOCATION,
                DIVIDEND_ALLOCATION.ORGANISATION_ID,
                DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID,
                DIVIDEND_ALLOCATION.COMPUTATION_RUN,
                DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID,
                DIVIDEND_ALLOCATION.BASIS_AMOUNT,
                DIVIDEND_ALLOCATION.GROSS,
                DIVIDEND_ALLOCATION.STATUS,
                DIVIDEND_ALLOCATION.CREATED_AT,
                DIVIDEND_ALLOCATION.UPDATED_AT,
            )
        allocations
            .fold(insert) { rows, allocation ->
                rows.values(
                    DSL.value(declaration.organisationId),
                    DSL.value(declaration.id),
                    DSL.value(declaration.requestedRun),
                    DSL.value(allocation.shareAccountId),
                    DSL.value(allocation.basisAmount),
                    DSL.value(allocation.gross),
                    DSL.inline(COMPUTED),
                    now,
                    now,
                )
            }.execute()
    }

    override fun complete(
        declaration: DividendDeclaration,
        total: BigDecimal,
    ): Boolean =
        dsl
            .update(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.COMPUTATION_RUN, declaration.requestedRun)
            .set(DIVIDEND_DECLARATION.TOTAL_DECLARED, total)
            .set(DIVIDEND_DECLARATION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DIVIDEND_DECLARATION.ROW_VERSION, DIVIDEND_DECLARATION.ROW_VERSION.plus(1))
            .where(DIVIDEND_DECLARATION.ORGANISATION_ID.eq(declaration.organisationId))
            .and(DIVIDEND_DECLARATION.ID.eq(declaration.id))
            .and(DIVIDEND_DECLARATION.STATUS.eq(DividendDeclarationStatus.DRAFT.name))
            .and(DIVIDEND_DECLARATION.REQUESTED_RUN.eq(declaration.requestedRun))
            .and(DIVIDEND_DECLARATION.COMPUTATION_RUN.lt(declaration.requestedRun))
            .execute() == 1

    override fun page(
        declaration: DividendDeclaration,
        route: DividendPayoutRoute?,
        page: Int,
        size: Int,
    ): SharePage<DividendAllocation> {
        val wanted =
            when (route) {
                null -> DSL.noCondition()
                DividendPayoutRoute.PAYABLE -> dividendStillOwed(declaration)
                else -> DIVIDEND_ALLOCATION.PAYOUT_ROUTE.eq(route.name)
            }
        val matches =
            DIVIDEND_ALLOCATION.ORGANISATION_ID
                .eq(declaration.organisationId)
                .and(DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID.eq(declaration.id))
                .and(DIVIDEND_ALLOCATION.COMPUTATION_RUN.eq(declaration.computationRun))
                .and(wanted)
        return SharePage(
            totalItems = dsl.fetchCount(DIVIDEND_ALLOCATION, matches).toLong(),
            items =
                dsl
                    .select(
                        DIVIDEND_ALLOCATION.asterisk(),
                        SHARE_ACCOUNT.ACCOUNT_NUMBER,
                        SHARE_ACCOUNT.MEMBER_ID,
                        SHARE_PRODUCT.CODE,
                        SHARE_PRODUCT.CURRENCY_CODE,
                    ).from(DIVIDEND_ALLOCATION)
                    .join(SHARE_ACCOUNT)
                    .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(DIVIDEND_ALLOCATION.ORGANISATION_ID))
                    .and(SHARE_ACCOUNT.ID.eq(DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID))
                    .join(SHARE_PRODUCT)
                    .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                    .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                    .where(matches)
                    .orderBy(SHARE_ACCOUNT.ACCOUNT_NUMBER)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch {
                        DividendAllocation(
                            id = checkNotNull(it[DIVIDEND_ALLOCATION.ID]),
                            shareAccountId = checkNotNull(it[DIVIDEND_ALLOCATION.SHARE_ACCOUNT_ID]),
                            accountNumber = checkNotNull(it[SHARE_ACCOUNT.ACCOUNT_NUMBER]),
                            memberId = checkNotNull(it[SHARE_ACCOUNT.MEMBER_ID]),
                            productCode = checkNotNull(it[SHARE_PRODUCT.CODE]),
                            currencyCode = checkNotNull(it[SHARE_PRODUCT.CURRENCY_CODE]),
                            basisAmount = checkNotNull(it[DIVIDEND_ALLOCATION.BASIS_AMOUNT]),
                            gross = checkNotNull(it[DIVIDEND_ALLOCATION.GROSS]),
                            status =
                                DividendAllocationStatus.valueOf(
                                    checkNotNull(it[DIVIDEND_ALLOCATION.STATUS]),
                                ),
                            split = it.split(),
                            journalEntryId = it[DIVIDEND_ALLOCATION.JOURNAL_ENTRY_ID],
                            taxJournalEntryId = it[DIVIDEND_ALLOCATION.TAX_JOURNAL_ENTRY_ID],
                            payoutRoute =
                                it[DIVIDEND_ALLOCATION.PAYOUT_ROUTE]
                                    ?.let(DividendPayoutRoute::valueOf),
                        )
                    },
        )
    }

    /** A movement that is no reversal and was not reversed. */
    private fun standing(): Condition {
        val reversal = SHARE_MOVEMENT.`as`("reversal")
        return SHARE_MOVEMENT.REVERSES_MOVEMENT_ID.isNull.andNotExists(
            dsl
                .selectOne()
                .from(reversal)
                .where(reversal.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
                .and(reversal.REVERSES_MOVEMENT_ID.eq(SHARE_MOVEMENT.ID)),
        )
    }

    private fun Record.split(): DividendSplit? =
        this[DIVIDEND_ALLOCATION.NET]?.let { net ->
            DividendSplit(
                checkNotNull(this[DIVIDEND_ALLOCATION.WITHHOLDING_TAX]),
                checkNotNull(this[DIVIDEND_ALLOCATION.ARREARS_TO_SHARES]),
                net,
            )
        }

    private companion object {
        const val COMPUTED = "COMPUTED"
        val NOTHING = BigDecimal.ZERO to BigDecimal.ZERO
    }
}
