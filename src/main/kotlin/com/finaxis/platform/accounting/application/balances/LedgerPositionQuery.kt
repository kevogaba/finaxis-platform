package com.finaxis.platform.accounting.application.balances

import java.time.LocalDate
import java.util.UUID

/**
 * How many of an account's `(branch, currency)` series carry a balance: the question account
 * deactivation asks (#368), as opposed to the account's single tenant-wide total
 * ([com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery]).
 *
 * The two answers differ exactly where deactivation must not be fooled. An account holding `+x` at
 * one branch and `-x` at another totals zero, and so does one holding offsetting series in two
 * currencies, yet every branch-scoped trial balance still shows a balance on it, and only a
 * journal that moves the balance out (a reversal, or a manual-journal transfer) can clear it.
 * Deactivation is irreversible, so it asks per series.
 *
 * A series is what `gl_account_daily_balance` is keyed by: the account, a branch (null is head
 * office) and the **functional** currency the amounts are expressed in, which `V14` says is never
 * the transaction currency. A tenant has one functional currency, frozen once it posts, so an
 * account has one series per branch. A second functional currency in the same branch would be its
 * own series only in the unprojected delta, which groups by the line's functional currency code
 * (`journal_line.functional_currency_code`); the projection stamps the tenant's single functional
 * currency on every row it writes, so it never holds one. What no bounded read can see is an
 * account's balance in its own transaction currency, which the projection does not carry: for an
 * account outside the functional currency, deactivation asks
 * [TransactionCurrencyPositionQuery] for that too (ADR 0050 decision 10).
 */
fun interface LedgerPositionQuery {
    /**
     * The number of the account's series whose closing signed functional balance as of [asOfDate]
     * is other than zero; zero when it has none, including when it has no lines at all.
     *
     * Tenant-scoped by parameter and bounded: the answer is the latest trusted checkpoint of each
     * projected series plus the journal lines recorded after it, grouped per series, so it costs
     * the days a posting can be backdated by and not the account's whole history. It takes no lock.
     */
    fun openSeriesAsOf(
        organisationId: UUID,
        accountId: UUID,
        asOfDate: LocalDate,
    ): Int
}
