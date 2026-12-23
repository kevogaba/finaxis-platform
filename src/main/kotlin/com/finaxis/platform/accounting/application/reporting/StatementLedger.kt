package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.CashFlowSection
import java.math.BigDecimal
import java.util.UUID

/**
 * A line of a pack as a statement presents it: its label already in the statement's language.
 * [section] is set for a cash-flow line only.
 */
internal data class StatementLine(
    val id: UUID,
    val lineCode: String,
    val label: String,
    val section: CashFlowSection?,
)

/**
 * What a statement is computed from, for one window: every account's signed functional balance
 * (debit positive) the day [before] the window and at its end ([after]), and the movement of each
 * [MovementClass] inside it. An account absent from a map is nil there.
 */
internal data class WindowLedger(
    val classes: Map<UUID, AccountClass>,
    val before: Map<UUID, BigDecimal>,
    val after: Map<UUID, BigDecimal>,
    val classed: Map<MovementClass, Map<UUID, BigDecimal>>,
) {
    /** The income and expense accounts. */
    val profitAndLoss: List<UUID> = classes.filterValues { it.isProfitAndLoss() }.keys.toList()

    /** Every asset, liability and equity account. */
    val onTheSheet: List<UUID> = classes.filterValues { !it.isProfitAndLoss() }.keys.toList()

    fun before(account: UUID): BigDecimal = before[account] ?: BigDecimal.ZERO

    fun after(account: UUID): BigDecimal = after[account] ?: BigDecimal.ZERO

    fun movement(
        movementClass: MovementClass,
        account: UUID,
    ): BigDecimal = classed[movementClass]?.get(account) ?: BigDecimal.ZERO

    /** Whether any figure of a statement is taken from [account]. */
    fun carries(account: UUID): Boolean =
        before(account).signum() != 0 ||
            after(account).signum() != 0 ||
            classed.values.any { (it[account]?.signum() ?: 0) != 0 }

    /** The movement that belongs to no [MovementClass]: the remainder of the whole movement. */
    fun ordinary(account: UUID): BigDecimal =
        MovementClass.entries.fold(after(account).subtract(before(account))) { rest, each ->
            rest.subtract(movement(each, account))
        }

    private fun AccountClass.isProfitAndLoss() =
        this == AccountClass.INCOME || this == AccountClass.EXPENSE
}

internal fun <T> List<T>.total(amount: (T) -> BigDecimal): BigDecimal =
    fold(BigDecimal.ZERO) { sum, item -> sum.add(amount(item)) }
