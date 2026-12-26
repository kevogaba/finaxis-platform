package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * Proves the members' shares against the `SHARE_CAPITAL` control account (#557, ADR 0064 D1). The
 * aggregate sums movements, which have dates; the balances and totals kept beside them have none,
 * so [positionViolations] compares those with the movements. It reads on the transaction
 * accounting calls it in, whose snapshot the proof is of.
 */
@Component
class JooqShareCapitalProof(
    private val dsl: DSLContext,
) : SubledgerProofProvider {
    override val providerName = "shares"

    override fun supports(kind: ControlSubledgerKind) = kind == ControlSubledgerKind.SHARE_CAPITAL

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? {
        val paid = DSL.sum(SHARE_MOVEMENT.AMOUNT)
        val accounts = DSL.countDistinct(SHARE_ACCOUNT.ID)
        val row =
            dsl
                .select(paid, accounts)
                .from(SHARE_MOVEMENT)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
                .and(SHARE_ACCOUNT.ID.eq(SHARE_MOVEMENT.SHARE_ACCOUNT_ID))
                .join(SHARE_PRODUCT)
                .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(query.organisationId))
                .and(SHARE_MOVEMENT.VALUE_DATE.le(query.asOfDate))
                .and(SHARE_PRODUCT.CURRENCY_CODE.eq(query.currencyCode))
                .and(
                    query.branchId?.let { SHARE_ACCOUNT.BRANCH_ID.eq(it) } ?: DSL.noCondition(),
                ).fetchSingle()
        // The sum of no rows is null: the scope has no positions.
        return row.get(paid)?.let {
            SubledgerAggregate(
                balance = it.negate(),
                currencyCode = query.currencyCode,
                positionCount = row.get(accounts).toLong(),
            )
        }
    }

    override fun positionViolations(organisationId: UUID): Int =
        dsl.fetchCount(
            dsl
                .select(SHARE_ACCOUNT.ID)
                .from(SHARE_ACCOUNT)
                .leftJoin(SHARE_BALANCE)
                .on(SHARE_BALANCE.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(SHARE_ACCOUNT.ID))
                .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SHARE_BALANCE.PAID_AMOUNT.isDistinctFrom(movedOnAccount())),
        ) +
            dsl.fetchCount(
                dsl
                    .select(SHARE_CAPITAL_TOTAL.CURRENCY_CODE)
                    .from(SHARE_CAPITAL_TOTAL)
                    .where(SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(organisationId))
                    .and(SHARE_CAPITAL_TOTAL.PAID_AMOUNT.ne(heldInCurrency())),
            ) + currenciesWithoutTotal(organisationId)

    /** Currencies in which members hold shares and the tenant has no total at all. */
    private fun currenciesWithoutTotal(organisationId: UUID): Int =
        dsl.fetchCount(
            dsl
                .select(SHARE_PRODUCT.CURRENCY_CODE)
                .from(SHARE_BALANCE)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_BALANCE.ORGANISATION_ID))
                .and(SHARE_ACCOUNT.ID.eq(SHARE_BALANCE.SHARE_ACCOUNT_ID))
                .join(SHARE_PRODUCT)
                .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                .where(SHARE_BALANCE.ORGANISATION_ID.eq(organisationId))
                .andNotExists(
                    dsl
                        .selectOne()
                        .from(SHARE_CAPITAL_TOTAL)
                        .where(SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(organisationId))
                        .and(SHARE_CAPITAL_TOTAL.CURRENCY_CODE.eq(SHARE_PRODUCT.CURRENCY_CODE)),
                ).groupBy(SHARE_PRODUCT.CURRENCY_CODE)
                .having(DSL.sum(SHARE_BALANCE.PAID_AMOUNT).ne(BigDecimal.ZERO)),
        )

    /** What the movements of the outer query's account add up to. */
    private fun movedOnAccount(): Field<BigDecimal?> =
        DSL.field(
            dsl
                .select(DSL.coalesce(DSL.sum(SHARE_MOVEMENT.AMOUNT), BigDecimal.ZERO))
                .from(SHARE_MOVEMENT)
                .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(SHARE_ACCOUNT.ID)),
        )

    /** What the balances in the currency of the outer query's total add up to. */
    private fun heldInCurrency(): Field<BigDecimal?> =
        DSL.field(
            dsl
                .select(DSL.coalesce(DSL.sum(SHARE_BALANCE.PAID_AMOUNT), BigDecimal.ZERO))
                .from(SHARE_BALANCE)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_BALANCE.ORGANISATION_ID))
                .and(SHARE_ACCOUNT.ID.eq(SHARE_BALANCE.SHARE_ACCOUNT_ID))
                .join(SHARE_PRODUCT)
                .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                .where(SHARE_BALANCE.ORGANISATION_ID.eq(SHARE_CAPITAL_TOTAL.ORGANISATION_ID))
                .and(SHARE_PRODUCT.CURRENCY_CODE.eq(SHARE_CAPITAL_TOTAL.CURRENCY_CODE)),
        )
}
