package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.domain.AccountClass
import java.math.BigDecimal
import java.util.UUID

/** The rows of one column of the changes in equity, credit positive. */
data class EquityRows(
    val opening: BigDecimal,
    val surplus: BigDecimal,
    val yearEndClose: BigDecimal,
    val appropriation: BigDecimal,
    val otherMovements: BigDecimal,
    val closing: BigDecimal,
) {
    /** The two columns added row by row. */
    operator fun plus(other: EquityRows) =
        EquityRows(
            opening.add(other.opening),
            surplus.add(other.surplus),
            yearEndClose.add(other.yearEndClose),
            appropriation.add(other.appropriation),
            otherMovements.add(other.otherMovements),
            closing.add(other.closing),
        )
}

/** The column of one `EQUITY_COMPONENT` line. */
data class EquityComponentFigures(
    val lineCode: String,
    val label: String,
    val rows: EquityRows,
)

/**
 * The changes in equity of one window: a column per component, one for the earnings not yet closed
 * into equity, and their [total]. [assetsLessLiabilities] is the balance sheet's at the window's
 * end, which the total's closing must equal.
 */
data class ChangesInEquityFigures(
    val components: List<EquityComponentFigures>,
    val unclosedEarnings: EquityRows,
    val total: EquityRows,
    val assetsLessLiabilities: BigDecimal,
) {
    /** True when the closing equity is the assets less the liabilities. */
    val reconciled: Boolean
        get() = total.closing.compareTo(assetsLessLiabilities) == 0
}

/**
 * The changes in equity over a [WindowLedger] (ADR 0061 D12, W6). The opening balances are the
 * opening position, as in the cash flow, so both statements start from the same books.
 */
internal object ChangesInEquityPolicy {
    /** The figures: [lineOf] names the line of [lines] each equity account is classified to. */
    fun figures(
        ledger: WindowLedger,
        lines: List<StatementLine>,
        lineOf: Map<UUID, UUID>,
    ): ChangesInEquityFigures {
        val equity = ledger.classes.filterValues { it == AccountClass.EQUITY }.keys
        val byLine = equity.groupBy { lineOf[it] }
        val components =
            lines.map { line ->
                val accounts = byLine[line.id].orEmpty()
                EquityComponentFigures(line.lineCode, line.label, rows(ledger, accounts, false))
            }
        val unclosed = rows(ledger, ledger.profitAndLoss, true)
        return ChangesInEquityFigures(
            components = components,
            unclosedEarnings = unclosed,
            total = components.map { it.rows }.fold(unclosed, EquityRows::plus),
            assetsLessLiabilities =
                ledger.classes
                    .filterValues {
                        it == AccountClass.ASSET || it == AccountClass.LIABILITY
                    }.keys
                    .toList()
                    .total { ledger.after(it) },
        )
    }

    /**
     * One column's rows. What moved without being a close or an appropriation is the surplus in
     * the earnings column and the other movements in a component's.
     */
    private fun rows(
        ledger: WindowLedger,
        accounts: Collection<UUID>,
        earnings: Boolean,
    ): EquityRows {
        val list = accounts.toList()

        fun credit(amount: (UUID) -> BigDecimal) = list.total(amount).negate()

        val moved =
            credit {
                ledger.ordinary(it).add(ledger.movement(MovementClass.REVALUATION, it))
            }
        return EquityRows(
            opening =
                credit { ledger.before(it).add(ledger.movement(MovementClass.OPENING, it)) },
            surplus = if (earnings) moved else BigDecimal.ZERO,
            yearEndClose = credit { ledger.movement(MovementClass.CLOSING, it) },
            appropriation = credit { ledger.movement(MovementClass.APPROPRIATION, it) },
            otherMovements = if (earnings) BigDecimal.ZERO else moved,
            closing = credit { ledger.after(it) },
        )
    }
}
