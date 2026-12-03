package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.balances.BalanceKey
import com.finaxis.platform.accounting.application.balances.LedgerSeriesMovementSource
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
 */
@Component
class JooqLedgerSeriesMovementSource(
    private val dsl: DSLContext,
) : LedgerSeriesMovementSource {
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
                    currencyCode = record.value2()!!.trim(),
                ) to (record.value3() ?: BigDecimal.ZERO)
            }
}
