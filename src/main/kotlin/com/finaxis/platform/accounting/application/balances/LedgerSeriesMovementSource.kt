package com.finaxis.platform.accounting.application.balances

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The journal side of a per-series balance: the delta of a checkpoint-plus-delta read, **kept apart
 * per series** (#368).
 *
 * Separate from [LedgerMovementSource], whose [LedgerMovementSource.signedMovement] is the same
 * range summed into one figure, so that port stays the projection's rebuild source and this one is
 * only what [LedgerPositionQuery] needs. Tenant-scoped by parameter and bounded, as `INV-15`
 * requires, and served by `idx_journal_line_account_date`.
 */
fun interface LedgerSeriesMovementSource {
    /**
     * The signed functional movement of every `(branch, functional currency)` key the account has
     * lines in, after [afterDate] exclusive and up to [toDate] inclusive, in one grouped scan.
     *
     * The key is exactly what the projection is keyed by, so a checkpoint row and a delta entry of
     * one series meet under one [BalanceKey]: a null branch is head office, and the currency is the
     * line's functional currency (`V14`: never the transaction currency). Series with no line in
     * the range are absent. Bounded by the days a posting can be backdated by on a tenant whose
     * projection is current, like [LedgerMovementSource.signedMovement].
     */
    fun signedMovementBySeries(
        organisationId: UUID,
        accountId: UUID,
        afterDate: LocalDate,
        toDate: LocalDate,
    ): Map<BalanceKey, BigDecimal>
}
