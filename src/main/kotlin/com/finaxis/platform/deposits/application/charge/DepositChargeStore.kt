package com.finaxis.platform.deposits.application.charge

import com.finaxis.platform.deposits.application.interest.InterestScope
import com.finaxis.platform.deposits.domain.MonthChargeKind
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** One kind of charge of one month for the accounts of a product in a branch. */
data class MonthCharge(
    val scope: InterestScope,
    val kind: MonthChargeKind,
    val month: YearMonth,
)

/** How far a charge is: [accounts] paid it, and [lastAccountId] was looked at last. */
data class ChargeRun(
    val id: UUID,
    val charge: MonthCharge,
    val lastAccountId: UUID?,
    val accounts: Int,
)

/** What an account of a batch has now, and what it held when the month ended. */
data class ChargeableAccount(
    val accountId: UUID,
    val available: BigDecimal,
    val heldAtMonthEnd: BigDecimal,
) {
    override fun toString(): String = "ChargeableAccount(accountId=$accountId)"
}

/**
 * The persistence port of the month-end charges (#597). **Only [MonthCharges] may use it**
 * (`DepositLedgerRuleTests`). Each method joins the caller's transaction.
 */
interface DepositChargeStore {
    /**
     * How far [charge] is, begun when it had not, and locked; null once it is done. Every account
     * is looked at once, so what one could not pay is not taken from money that comes in later.
     */
    fun hold(charge: MonthCharge): ChargeRun?

    /**
     * The next [limit] accounts of [run] by id, locked, that were open for the whole month and are
     * in use. A frozen account is not charged.
     */
    fun next(
        run: ChargeRun,
        limit: Int,
    ): List<ChargeableAccount>

    /** Takes [amounts] from their accounts, as journal [journalEntryId] posted them on [on]. */
    fun take(
        charge: MonthCharge,
        amounts: Map<UUID, BigDecimal>,
        journalEntryId: UUID,
        on: LocalDate,
    )

    /** Stores that [run], which the caller holds, came to where it says. */
    fun advance(run: ChargeRun)

    /** Ends [run], which the caller holds. */
    fun finish(run: ChargeRun)
}
