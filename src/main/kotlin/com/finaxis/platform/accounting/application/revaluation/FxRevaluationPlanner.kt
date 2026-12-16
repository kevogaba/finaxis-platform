package com.finaxis.platform.accounting.application.revaluation

import com.finaxis.platform.accounting.application.rates.ApprovedExchangeRates
import com.finaxis.platform.accounting.application.reporting.LedgerBalanceSnapshot
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.accounting.domain.MoneyPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Works out a period-end revaluation (ADR 0055 decision 1), the one computation the preview, the
 * run and the close's readiness check all ask for.
 *
 * For each monetary foreign account and branch scope with a position at [LocalDate] `P`, it reads
 * `F` (own-currency) and `Φ` (functional) as of `P` through [LedgerBalanceSnapshot], the checkpoint
 * plus delta composition every report uses (ADR 0053), and the approved `CLOSING` rate dated
 * exactly `P` through [ApprovedExchangeRates.approvedOn] (ADR 0054). It compares **nothing**
 * against a tolerance: the rate is the approved reference itself.
 *
 * **A branch scope is one series.** The snapshot answers a whole tenant, or one branch; the
 * head-office and branchless series is therefore the tenant's balance less every branch's, so each
 * position is derived from reads the reports already prove rather than from a query of its own. It
 * costs one snapshot read per branch of the tenant, bounded by the tenant's branch count. The
 * ledger is read as the caller's transaction sees it: the run holds the period `FOR SHARE`, a close
 * holds it exclusively, and a posting that lands after the read is the readiness check's to find.
 *
 * A position is any with `F` or `Φ` other than zero: an account whose own-currency balance is zero
 * and whose functional residue is not is still revalued, to a target of zero, which is how a closed
 * position's residue is cleared (decision 8).
 */
@Component
class FxRevaluationPlanner(
    private val store: FxRevaluationScope,
    private val balances: LedgerBalanceSnapshot,
    private val rates: ApprovedExchangeRates,
) {
    /** The plan at [asOf] for a tenant whose functional currency is [functionalCurrency]. */
    fun plan(
        organisationId: UUID,
        asOf: LocalDate,
        functionalCurrency: String,
    ): RevaluationPlan {
        val accounts = store.monetaryForeignAccounts(organisationId, functionalCurrency)
        if (accounts.isEmpty()) {
            return RevaluationPlan(asOf, emptyList(), emptyList())
        }
        val positions = positions(organisationId, asOf, functionalCurrency, accounts)
        val currencies = positions.map { it.currencyCode }.toSet()
        val closing =
            rates
                .approvedOn(organisationId, currencies, ExchangeRateType.CLOSING, asOf)
                .mapValues { (_, row) ->
                    ClosingRate(row.id, row.currencyCode, row.rateDate, row.functionalPerUnitRate)
                }
        val digits = MoneyPolicy.requireCurrency(functionalCurrency).defaultFractionDigits
        val lines =
            positions.map { position ->
                val rate = closing[position.currencyCode]
                if (rate == null) {
                    RevaluationLine(position, null, null, null)
                } else {
                    val target =
                        FxRevaluationPolicy.target(
                            position.foreignBalance,
                            rate.functionalPerUnitRate,
                            digits,
                        )
                    RevaluationLine(
                        position,
                        rate,
                        target,
                        FxRevaluationPolicy.adjustment(target, position.functionalBalance),
                    )
                }
            }
        return RevaluationPlan(asOf, lines, (currencies - closing.keys).sorted())
    }

    private fun positions(
        organisationId: UUID,
        asOf: LocalDate,
        functionalCurrency: String,
        accounts: List<RevaluableAccount>,
    ): List<RevaluationPosition> {
        val tenantWide = balances.balancesAsOf(organisationId, null, functionalCurrency, asOf)
        val byBranch =
            store.branchIds(organisationId).associateWith {
                balances.balancesAsOf(organisationId, it, functionalCurrency, asOf)
            }
        return accounts
            .sortedBy { it.accountCode }
            .flatMap { account ->
                val branchPositions =
                    byBranch.entries.map { (branchId, read) ->
                        val own = read[account.accountId]
                        position(
                            account,
                            branchId,
                            own?.accountCurrency ?: BigDecimal.ZERO,
                            own?.functional ?: BigDecimal.ZERO,
                        )
                    }
                val total = tenantWide[account.accountId]
                val head =
                    position(
                        account,
                        null,
                        (total?.accountCurrency ?: BigDecimal.ZERO)
                            .subtract(branchPositions.sumOf { it.foreignBalance }),
                        (total?.functional ?: BigDecimal.ZERO)
                            .subtract(branchPositions.sumOf { it.functionalBalance }),
                    )
                (listOf(head) + branchPositions.sortedBy { it.branchId.toString() })
                    .filter {
                        it.foreignBalance.signum() != 0 || it.functionalBalance.signum() != 0
                    }
            }
    }

    private fun position(
        account: RevaluableAccount,
        branchId: UUID?,
        foreign: BigDecimal,
        functional: BigDecimal,
    ) = RevaluationPosition(
        accountId = account.accountId,
        accountCode = account.accountCode,
        currencyCode = account.currencyCode,
        branchId = branchId,
        foreignBalance = foreign,
        functionalBalance = functional,
    )
}
