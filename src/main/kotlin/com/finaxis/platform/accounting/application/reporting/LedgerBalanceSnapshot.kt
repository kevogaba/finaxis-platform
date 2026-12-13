package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.application.balances.ProjectionCheckpointRule
import com.finaxis.platform.accounting.application.balances.SignedBalances
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Every account's signed balance at the close of one date, for a whole tenant or one branch.
 *
 * **The one place the checkpoint-plus-delta composition is written for a tenant-wide read.** A
 * trial balance needs it for its opening column and a balance sheet needs it for every line, and
 * those are the same question asked twice — so they ask it here rather than each carrying its own
 * copy. The rule that places the checkpoint is shared one level further down, with the per-account
 * reader: a rule this subtle does not survive being implemented twice.
 *
 * The composition is the one
 * [com.finaxis.platform.accounting.application.balances.DailyBalanceReader] documents for a single
 * account, applied to the chart at once: a checkpoint taken where no unprojected line can reach it,
 * plus the journal over everything after it. The checkpoint's date is chosen by
 * [ProjectionCheckpointRule] — **the same instance of the rule the per-account reader asks**, not a
 * copy of it (BAL-03) — so a posting backdated onto an already-projected day, or a straggler the
 * build has not yet caught, is in the delta rather than lost between the two halves.
 *
 * Balances are **signed in the ledger's own convention** — debits positive, credits negative
 * (`INV-3`) — and an account absent from the result has a zero balance rather than an unknown one.
 */
@Component
class LedgerBalanceSnapshot(
    private val checkpointRule: ProjectionCheckpointRule,
    private val checkpoints: BalanceCheckpointQueries,
    private val ledger: LedgerReportingQueries,
    private val chart: ChartReportingQueries,
) {
    /**
     * The functional balances at the close of [asOfDate]: [balancesAsOf] without the own-currency
     * half, for a read that needs only the functional figure.
     */
    fun signedBalancesAsOf(
        organisationId: UUID,
        branchId: UUID?,
        currencyCode: String,
        asOfDate: LocalDate,
    ): Map<UUID, BigDecimal> =
        compose(organisationId, branchId, currencyCode, asOfDate, emptySet())
            .mapValues { it.value.functional }

    /**
     * Balances at the close of [asOfDate] in both currencies (ADR 0053 decision 4).
     *
     * The projection's checkpoint carries both closings on the same row, so that half is free. The
     * delta is the journal's movement from the day after the checkpoint up to [asOfDate]: the
     * functional one for every account, index-only as before, and the own-currency one **only for
     * the tenant's foreign-currency accounts**, in one further bounded read of `amount` that is
     * skipped when there are none. A functional-currency account's own-currency delta is its
     * functional delta, so a tenant with no foreign account pays nothing.
     *
     * **The foreign accounts are derived here, from the chart's currencies against
     * [currencyCode]** (the tenant's functional currency), and never supplied by the caller: a
     * caller that left one out would have its checkpoint's own-currency closing added to a
     * *functional* delta, a figure in no currency at all. Skipped when the checkpoint already sits
     * on [asOfDate], the common case for a date the tenant has rolled past.
     */
    fun balancesAsOf(
        organisationId: UUID,
        branchId: UUID?,
        currencyCode: String,
        asOfDate: LocalDate,
    ): Map<UUID, SignedBalances> {
        val foreignAccountIds =
            chart
                .accountsById(organisationId)
                .values
                .filter { it.currencyCode != currencyCode }
                .map { it.accountId }
                .toSet()
        return compose(organisationId, branchId, currencyCode, asOfDate, foreignAccountIds)
    }

    private fun compose(
        organisationId: UUID,
        branchId: UUID?,
        currencyCode: String,
        asOfDate: LocalDate,
        foreignAccountIds: Set<UUID>,
    ): Map<UUID, SignedBalances> {
        val checkpointDate = checkpointRule.at(organisationId, asOfDate).date
        val balances =
            checkpoints
                .closingsAt(organisationId, branchId, currencyCode, checkpointDate)
                .toMutableMap()
        val deltaFrom = checkpointDate.plusDays(1)
        if (deltaFrom.isAfter(asOfDate)) {
            return balances
        }
        val ownDelta =
            ledger
                .accountCurrencyMovements(
                    organisationId,
                    branchId,
                    deltaFrom,
                    asOfDate,
                    foreignAccountIds,
                ).associate { it.accountId to it.debit.subtract(it.credit) }
        ledger
            .movementsByAccount(organisationId, branchId, deltaFrom, asOfDate)
            .forEach { movement ->
                val functional = movement.debit.subtract(movement.credit)
                // A foreign account with no own-currency movement cannot have a functional one,
                // every line moving both; zero is the honest reading of an absent row.
                val own =
                    if (movement.accountId in foreignAccountIds) {
                        ownDelta[movement.accountId] ?: BigDecimal.ZERO
                    } else {
                        functional
                    }
                balances.merge(movement.accountId, SignedBalances(functional, own)) { a, b ->
                    SignedBalances(
                        a.functional.add(b.functional),
                        a.accountCurrency.add(b.accountCurrency),
                    )
                }
            }
        return balances
    }
}
