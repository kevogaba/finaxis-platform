package com.finaxis.platform.accounting.application.balances

import java.util.UUID

/**
 * How many of a foreign-currency account's branches carry a balance **in the account's own
 * currency**: the half of deactivation's open-position question that [LedgerPositionQuery] cannot
 * answer (ADR 0050 decision 10).
 *
 * A foreign account's functional position is what the projection and [LedgerPositionQuery] read.
 * Its transaction-currency position is a second, independent number: a transfer can take the
 * account's USD back to zero while leaving a KES residue of unrealised FX, or the reverse, and an
 * account withdrawn while it still holds dollars has lost them from every report. So a foreign
 * account is open while either is non-zero.
 *
 * `gl_account_daily_balance` carries no transaction-currency dimension (`V14`), and a
 * transaction-currency balance per account is deferred with revaluation, so this is a scan of the
 * account's lines in its own currency - not a checkpoint plus a delta. It is asked only of an
 * account outside the functional currency, under that account's exclusive lock at deactivation,
 * which is rare and which a foreign account's volume does not yet make costly; it is tenant-scoped
 * by parameter and served by `idx_journal_line_account_date`.
 */
fun interface TransactionCurrencyPositionQuery {
    /**
     * The number of `(branch, transaction currency)` series of [accountId] whose signed amount,
     * over every line not in its functional currency, is other than zero; zero when there are
     * none. A null branch is head office.
     */
    fun openTransactionCurrencySeries(
        organisationId: UUID,
        accountId: UUID,
    ): Int
}
