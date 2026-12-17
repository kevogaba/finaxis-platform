package com.finaxis.platform.accounting.application.yearend

import com.finaxis.platform.accounting.application.reporting.ChartReportingQueries
import com.finaxis.platform.accounting.application.reporting.LedgerBalanceSnapshot
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationScope
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.PostingSide
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One income or expense account a year-end journal clears, with its signed balance at the end. */
data class ClearingLine(
    val accountId: UUID,
    val accountCode: String,
    /** Debits positive, credits negative (`INV-3`), in the functional currency. */
    val signedBalance: BigDecimal,
) {
    /** The side of the line that zeroes the balance: the opposite of the balance's own. */
    val side: PostingSide
        get() = if (signedBalance.signum() > 0) PostingSide.CREDIT else PostingSide.DEBIT
}

/**
 * What the close would post for one branch scope (`null` is head office, never every branch).
 *
 * @property netEarnings credits minus debits of the cleared accounts: positive for a profit. The
 *   retained-earnings line is on the credit side for a profit, the debit side for a loss, and
 *   absent when this is zero.
 */
data class ScopeClosePlan(
    val branchId: UUID?,
    val lines: List<ClearingLine>,
) {
    /** The scope's profit (positive) or loss (negative), in the functional currency. */
    val netEarnings: BigDecimal
        get() = lines.fold(BigDecimal.ZERO) { sum, line -> sum.subtract(line.signedBalance) }

    /** The side the retained-earnings line is on, or null when the scope breaks even. */
    val retainedEarningsSide: PostingSide?
        get() =
            when (netEarnings.signum()) {
                1 -> PostingSide.CREDIT
                -1 -> PostingSide.DEBIT
                else -> null
            }
}

/** Every branch scope with something to clear at [asOf], head office first. */
data class YearEndClosePlan(
    val asOf: LocalDate,
    val scopes: List<ScopeClosePlan>,
)

/**
 * Works out a year-end close (ADR 0059 decision 2), the one computation the preview and the close
 * ask for.
 *
 * For each branch scope it reads every account's signed functional balance as of the year's end
 * through [LedgerBalanceSnapshot], the checkpoint-plus-delta composition every report uses, and
 * keeps the `INCOME` and `EXPENSE` accounts with a non-zero balance. As in
 * [com.finaxis.platform.accounting.application.revaluation.FxRevaluationPlanner], the head-office
 * series is the tenant total less the branches. An account the close cleared earlier has a zero
 * balance now, so a re-close after a reopen plans only the difference and, when nothing moved,
 * nothing at all. A scope with nothing to clear is absent.
 *
 * Income and expense accounts are functional since `V48`, so one functional line zeroes both of an
 * account's figures.
 */
@Component
class YearEndClosePlanner(
    private val balances: LedgerBalanceSnapshot,
    private val chart: ChartReportingQueries,
    private val scope: FxRevaluationScope,
) {
    /** The plan at [asOf] for a tenant whose functional currency is [functionalCurrency]. */
    fun plan(
        organisationId: UUID,
        asOf: LocalDate,
        functionalCurrency: String,
    ): YearEndClosePlan {
        val profitAndLoss =
            chart
                .accountsById(organisationId)
                .values
                .filter {
                    it.accountClass == AccountClass.INCOME ||
                        it.accountClass == AccountClass.EXPENSE
                }.associateBy { it.accountId }
        if (profitAndLoss.isEmpty()) {
            return YearEndClosePlan(asOf, emptyList())
        }
        val tenantWide = balances.balancesAsOf(organisationId, null, functionalCurrency, asOf)
        val byBranch =
            scope
                .branchIds(organisationId)
                .sortedBy { it.toString() }
                .associateWith {
                    balances.balancesAsOf(
                        organisationId,
                        it,
                        functionalCurrency,
                        asOf,
                    )
                }
        val branchScopes =
            byBranch.map { (branchId, read) ->
                scopePlan(
                    branchId,
                    profitAndLoss.mapValues { read[it.key]?.functional },
                    profitAndLoss,
                )
            }
        val head =
            scopePlan(
                null,
                profitAndLoss.mapValues { (accountId, _) ->
                    (tenantWide[accountId]?.functional ?: BigDecimal.ZERO).subtract(
                        byBranch.values.sumOf { it[accountId]?.functional ?: BigDecimal.ZERO },
                    )
                },
                profitAndLoss,
            )
        return YearEndClosePlan(
            asOf,
            (listOf(head) + branchScopes).filter { it.lines.isNotEmpty() },
        )
    }

    private fun scopePlan(
        branchId: UUID?,
        signed: Map<UUID, BigDecimal?>,
        accounts: Map<UUID, com.finaxis.platform.accounting.application.reporting.ReportingAccount>,
    ) = ScopeClosePlan(
        branchId,
        signed
            .filter { (it.value ?: BigDecimal.ZERO).signum() != 0 }
            .map { (accountId, balance) ->
                ClearingLine(
                    accountId,
                    accounts.getValue(accountId).accountCode,
                    requireNotNull(balance),
                )
            }.sortedBy { it.accountCode },
    )
}
