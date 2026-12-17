package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.application.ledger.CarryingPosition
import com.finaxis.platform.accounting.application.ledger.SettlementCarryingReader
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The delta of a **series-keyed** checkpoint-plus-delta read (ADR 0058 decision 3): the signed
 * movement of one `(account, branch scope)` series after [afterDate] exclusive and up to [toDate]
 * inclusive, functional and in the account's own currency.
 *
 * Unlike [LedgerMovementSource.signedMovement], whose null branch applies no predicate and so
 * answers every branch together, a null [BalanceKey.branchId] here is **head office** and selects
 * `branch_id IS NULL`, the meaning every projection key carries. Tenant-scoped by the key and
 * bounded by the range, as `INV-15` requires; served by `idx_journal_line_account_date`.
 */
fun interface LedgerSeriesBalanceSource {
    /** The signed movement of [key]'s series over `(afterDate, toDate]`. */
    fun signedMovementOfSeries(
        key: BalanceKey,
        afterDate: LocalDate,
        toDate: LocalDate,
    ): SignedBalances
}

/**
 * The position a flagged settlement line reduces: **one series** as of the posting date, composed
 * as every balance is (ADR 0053 decision 4): the projection's checkpoint row for the series plus
 * the journal's delta for the same series, both currencies from one checkpoint and one delta.
 *
 * Deliberately not [DailyBalanceReader.balancesAsOf], where a null branch means every branch and a
 * branchless settlement would read the tenant's whole position, nor a scan of the account's lines
 * from inception. The read runs inside the posting's `SERIALIZABLE` transaction; correctness
 * against a concurrent settlement of the same series rests on its conflict detection and the retry
 * boundary (ADR 0058 decision 4), not on a lock.
 */
@Component
class CarryingBalanceReader(
    private val store: DailyBalanceStore,
    private val series: LedgerSeriesBalanceSource,
    private val checkpointRule: ProjectionCheckpointRule,
) : SettlementCarryingReader {
    override fun positionAsOf(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        accountCurrency: String,
        functionalCurrency: String,
        asOf: LocalDate,
    ): CarryingPosition {
        val key = BalanceKey(organisationId, accountId, branchId, functionalCurrency)
        val checkpointDate = checkpointRule.at(organisationId, asOf).date
        val row = store.latestRowAsOf(key, checkpointDate)
        val delta = series.signedMovementOfSeries(key, checkpointDate, asOf)
        return CarryingPosition(
            ownCurrency =
                (row?.closingSignedAccountCurrency ?: BigDecimal.ZERO).add(delta.accountCurrency),
            functional = (row?.closingSignedFunctional ?: BigDecimal.ZERO).add(delta.functional),
        )
    }
}
