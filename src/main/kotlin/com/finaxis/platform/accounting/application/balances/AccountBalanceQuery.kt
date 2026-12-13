package com.finaxis.platform.accounting.application.balances

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * One account's signed balance at one date in both currencies, with where it was read from.
 *
 * [functional] is in the tenant's functional currency and [accountCurrency] in the account's own
 * (ADR 0053); the two are equal for a functional-currency account. Both are debit positive.
 * [checkpointDate] and [projectionWatermark] are what
 * [com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceReading] records.
 */
data class AccountBalanceReading(
    val functional: BigDecimal,
    val accountCurrency: BigDecimal,
    val checkpointDate: LocalDate?,
    val projectionWatermark: LocalDate?,
)

/**
 * The per-account as-of balance in **both currencies from one checkpoint**: the balance the
 * account ledger opens from and the account balance route serves (ADR 0053 decisions 4 and 9).
 *
 * One port beside
 * [com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery], which keeps
 * answering the functional figure a reconciliation compares; both are answered by
 * [DailyBalanceReader] from the same read, so the two cannot disagree.
 *
 * **A null [branchId] means every branch**, as it does there, and not head office.
 */
fun interface AccountBalanceQuery {
    /** The account's balances at the close of [asOfDate], zero in both when it has no lines. */
    fun balancesAsOf(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        asOfDate: LocalDate,
    ): AccountBalanceReading
}
