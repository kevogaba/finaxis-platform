package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.balances.BalanceKey
import com.finaxis.platform.accounting.application.balances.LedgerSeriesBalanceSource
import com.finaxis.platform.accounting.application.balances.LedgerSeriesMovementSource
import com.finaxis.platform.accounting.application.balances.SignedBalances
import com.finaxis.platform.accounting.application.balances.TransactionCurrencyPositionQuery
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The `journal_line` aggregate behind [LedgerSeriesMovementSource]: one grouped scan of the range
 * [JooqDailyBalanceStore.signedMovement] sums, by `(branch_id, functional_currency_code)`.
 *
 * `functional_currency_code` is not in `idx_journal_line_account_date`'s `INCLUDE` list, so each
 * line in range costs a heap fetch - exactly what the summed read already pays for
 * `signed_functional_amount`, which is not in the index either. The range is the checkpoint's
 * delta, so the cost is bounded the same way. Every predicate carries the tenant.
 *
 * It also answers [TransactionCurrencyPositionQuery], the same grouping over the account's lines in
 * a transaction currency other than the functional one, signed by direction (ADR 0050 decision 10).
 */
@Component
class JooqLedgerSeriesMovementSource(
    private val dsl: DSLContext,
) : LedgerSeriesMovementSource,
    LedgerSeriesBalanceSource,
    TransactionCurrencyPositionQuery {
    override fun signedMovementBySeries(
        organisationId: UUID,
        accountId: UUID,
        afterDate: LocalDate,
        toDate: LocalDate,
    ): Map<BalanceKey, BigDecimal> =
        dsl
            .select(
                JOURNAL_LINE.BRANCH_ID,
                JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE,
                DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .and(JOURNAL_LINE.POSTING_DATE.le(toDate))
            .and(JOURNAL_LINE.POSTING_DATE.gt(afterDate))
            .groupBy(JOURNAL_LINE.BRANCH_ID, JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE)
            .fetch()
            .associate { record ->
                BalanceKey(
                    organisationId = organisationId,
                    accountId = accountId,
                    branchId = record.value1(),
                    currencyCode = record.value2().requireValue().trim(),
                ) to (record.value3() ?: BigDecimal.ZERO)
            }

    /**
     * One series' movement over the range in both currencies (ADR 0058 decision 3). The branch is
     * part of the key: `branch_id IS NULL` for head office, never a missing predicate. The signed
     * own-currency sum applies the direction here, as [openTransactionCurrencySeries] does, because
     * `journal_line` has no generated signed column for it.
     */
    override fun signedMovementOfSeries(
        key: BalanceKey,
        afterDate: LocalDate,
        toDate: LocalDate,
    ): SignedBalances {
        val record =
            dsl
                .select(
                    DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT),
                    DSL.sum(
                        DSL
                            .`when`(JOURNAL_LINE.DIRECTION.eq(DEBIT), JOURNAL_LINE.AMOUNT)
                            .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                    ),
                ).from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(key.organisationId))
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(key.accountId))
                .and(JOURNAL_LINE.POSTING_DATE.le(toDate))
                .and(JOURNAL_LINE.POSTING_DATE.gt(afterDate))
                .and(
                    key.branchId
                        ?.let { JOURNAL_LINE.BRANCH_ID.eq(it) }
                        ?: JOURNAL_LINE.BRANCH_ID.isNull,
                ).fetchOne()
        return SignedBalances(
            functional = record?.value1() ?: BigDecimal.ZERO,
            accountCurrency = record?.value2() ?: BigDecimal.ZERO,
        )
    }

    /**
     * `HAVING sum(signed amount) <> 0` per `(branch, currency)`, counted. The sign comes from the
     * direction, as `signed_functional_amount`'s does; there is no stored signed transaction
     * amount. A line in the functional currency is excluded: its amount equals its functional
     * amount (`chk_journal_line_same_currency_identity`), which [LedgerSeriesMovementSource]
     * already counts.
     */
    override fun openTransactionCurrencySeries(
        organisationId: UUID,
        accountId: UUID,
    ): Int {
        val signed =
            DSL
                .`when`(JOURNAL_LINE.DIRECTION.eq(DEBIT), JOURNAL_LINE.AMOUNT)
                .otherwise(JOURNAL_LINE.AMOUNT.neg())
        val open =
            dsl
                .select(JOURNAL_LINE.BRANCH_ID, JOURNAL_LINE.CURRENCY_CODE)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
                .and(JOURNAL_LINE.CURRENCY_CODE.ne(JOURNAL_LINE.FUNCTIONAL_CURRENCY_CODE))
                .groupBy(JOURNAL_LINE.BRANCH_ID, JOURNAL_LINE.CURRENCY_CODE)
                .having(DSL.sum(signed).ne(BigDecimal.ZERO))
        return dsl.fetchCount(open)
    }

    private companion object {
        const val DEBIT = "DEBIT"
    }
}
