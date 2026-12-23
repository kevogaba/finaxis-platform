package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.domain.CashFlowSection
import java.math.BigDecimal
import java.util.UUID

/** One line's amount on a cash-flow section; an inflow is positive. */
data class StatementLineAmount(
    val lineCode: String,
    val label: String,
    val amount: BigDecimal,
)

/** One section of the cash flow: its lines and its total. */
data class CashFlowSectionFigures(
    val lines: List<StatementLineAmount>,
    val total: BigDecimal,
)

/**
 * The figures of one indirect-method cash flow. [operating] includes [netSurplus] and
 * [unrealisedExchangeDifferences] in its total, which [netSurplus] derives from [netIncome] less
 * the earnings that came in with the opening balances ([openedEarnings]).
 */
data class CashFlowFigures(
    val openingCash: BigDecimal,
    val netIncome: BigDecimal,
    val openedEarnings: BigDecimal,
    val netSurplus: BigDecimal,
    val unrealisedExchangeDifferences: BigDecimal,
    val operating: CashFlowSectionFigures,
    val investing: CashFlowSectionFigures,
    val financing: CashFlowSectionFigures,
    val exchangeEffectOnCash: BigDecimal,
    val netChangeInCash: BigDecimal,
    val closingCash: BigDecimal,
) {
    /** True when the opening cash and the net change give the closing cash. */
    val reconciled: Boolean
        get() = openingCash.add(netChangeInCash).compareTo(closingCash) == 0
}

/**
 * The indirect-method cash flow over a [WindowLedger] (ADR 0061 D12, W6, B6).
 *
 * Every journal of the window is one movement class and each class balances, which is why the
 * statement ties out; it also ties out for a wrong split, so only figures with literal expected
 * values find one. The opening balances are the opening position, not a flow; a year-end close and
 * an appropriation move equity to equity; a revaluation is unrealised, so it is taken out of the
 * surplus and every non-cash line and shown once, on cash.
 */
internal object CashFlowPolicy {
    /** The figures: [lineOf] names the line of [lines] each account is classified to. */
    fun figures(
        ledger: WindowLedger,
        lines: List<StatementLine>,
        lineOf: Map<UUID, UUID>,
    ): CashFlowFigures {
        val cashLines = lines.filter { it.section == CashFlowSection.CASH }.map { it.id }.toSet()
        val (cash, rest) = ledger.onTheSheet.partition { lineOf[it] in cashLines }
        val profitAndLoss = ledger.profitAndLoss
        val netIncome =
            profitAndLoss
                .total { account ->
                    ledger
                        .after(account)
                        .subtract(ledger.before(account))
                        .subtract(ledger.movement(MovementClass.CLOSING, account))
                }.negate()
        val openedEarnings =
            profitAndLoss.total { ledger.movement(MovementClass.OPENING, it) }.negate()
        val netSurplus = netIncome.subtract(openedEarnings)
        val unrealised = profitAndLoss.total { ledger.movement(MovementClass.REVALUATION, it) }
        val byLine = rest.groupBy { lineOf[it] }

        fun section(
            section: CashFlowSection,
            added: BigDecimal = BigDecimal.ZERO,
        ): CashFlowSectionFigures {
            val amounts =
                lines.filter { it.section == section }.map { line ->
                    val accounts = byLine[line.id].orEmpty()
                    StatementLineAmount(
                        line.lineCode,
                        line.label,
                        accounts.total { ledger.ordinary(it) }.negate(),
                    )
                }
            return CashFlowSectionFigures(amounts, amounts.total { it.amount }.add(added))
        }

        val operating = section(CashFlowSection.OPERATING, netSurplus.add(unrealised))
        val investing = section(CashFlowSection.INVESTING)
        val financing = section(CashFlowSection.FINANCING)
        val effect = cash.total { ledger.movement(MovementClass.REVALUATION, it) }
        return CashFlowFigures(
            openingCash =
                cash.total { ledger.before(it).add(ledger.movement(MovementClass.OPENING, it)) },
            netIncome = netIncome,
            openedEarnings = openedEarnings,
            netSurplus = netSurplus,
            unrealisedExchangeDifferences = unrealised,
            operating = operating,
            investing = investing,
            financing = financing,
            exchangeEffectOnCash = effect,
            netChangeInCash =
                operating.total
                    .add(investing.total)
                    .add(financing.total)
                    .add(effect),
            closingCash = cash.total { ledger.after(it) },
        )
    }
}
