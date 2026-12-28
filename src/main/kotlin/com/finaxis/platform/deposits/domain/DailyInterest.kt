package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.Month
import java.time.Year

/** An amount that earns interest from [earnsFrom] on, until the day it was [undoneOn], if any. */
data class EarningAmount(
    val amount: BigDecimal,
    val earnsFrom: LocalDate,
    val undoneOn: LocalDate? = null,
) {
    override fun toString(): String = "EarningAmount(earnsFrom=$earnsFrom)"
}

/**
 * What savings earn in a day (ADR 0068 N5): the balance at the end of the day, at the rates and
 * day count of the terms in force that day, to six decimals. A day without terms earns nothing.
 */
class DailyInterest(
    private val termsOn: (LocalDate) -> DepositTerms?,
) {
    /** What [balance] earns on [day]. */
    fun on(
        day: LocalDate,
        balance: BigDecimal,
    ): BigDecimal {
        val terms = termsOn(day)
        val earns =
            terms != null &&
                terms.rateTiers.isNotEmpty() &&
                balance.signum() > 0 &&
                balance >= terms.minimumInterestBalance
        if (!earns) return BigDecimal.ZERO
        checkNotNull(terms)
        val yearly =
            if (terms.tierMethod == TierMethod.SLICE) {
                terms.rateTiers.withIndex().sumOf { (index, tier) ->
                    val top = terms.rateTiers.getOrNull(index + 1)?.from ?: balance
                    (balance.min(top) - tier.from).max(BigDecimal.ZERO) * tier.rate
                }
            } else {
                balance * terms.rateTiers.last { it.from <= balance }.rate
            }
        val daysOfYear = PERCENT * BigDecimal(basis(terms.dayCount, day))
        return yearly.divide(daysOfYear, SCALE, RoundingMode.HALF_EVEN)
    }

    /**
     * What an account earned from [from] to [to], when its balance is [balanceNow] after
     * [movements], which are all of them that earn from [from] on or later.
     */
    fun between(
        from: LocalDate,
        to: LocalDate,
        balanceNow: BigDecimal,
        movements: List<EarningAmount>,
    ): BigDecimal =
        days(from, to).sumOf { day ->
            on(day, balanceNow - movements.filter { it.earnsFrom > day }.sumOf { it.amount })
        }

    /**
     * What an account had earned before [undoneOn] on the money that was undone that day.
     * [history] is every amount the account ever held, with when it was undone.
     */
    fun onUndone(
        undoneOn: LocalDate,
        history: List<EarningAmount>,
    ): BigDecimal {
        val from = history.filter { it.undoneOn == undoneOn }.minOfOrNull { it.earnsFrom }
        return if (from == null) {
            BigDecimal.ZERO
        } else {
            days(from, undoneOn.minusDays(1)).sumOf { day ->
                val held = history.filter { it.earnsFrom <= day }
                val then = held.filter { it.undoneOn == null || it.undoneOn >= undoneOn }
                val since = held.filter { it.undoneOn == null || it.undoneOn > undoneOn }
                on(day, then.sumOf { it.amount }) - on(day, since.sumOf { it.amount })
            }
        }
    }

    private fun days(
        from: LocalDate,
        to: LocalDate,
    ): Sequence<LocalDate> = generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }

    private fun basis(
        dayCount: DayCount,
        day: LocalDate,
    ): Int =
        when (dayCount) {
            DayCount.ACTUAL_365 -> DAYS_IN_YEAR
            DayCount.ACTUAL_360 -> DAYS_IN_BANK_YEAR
            DayCount.ACTUAL_ACTUAL -> Year.of(day.year).length()
        }

    private companion object {
        const val SCALE = 6
        const val DAYS_IN_YEAR = 365
        const val DAYS_IN_BANK_YEAR = 360
        val PERCENT = BigDecimal(100)
    }
}

/**
 * Whether interest is paid at the end of [day]. A product that stopped paying interest still owes
 * what was earned before, which is paid at the end of the month.
 */
fun InterestPayment.isDueOn(day: LocalDate): Boolean {
    if (day.plusDays(1).dayOfMonth != 1) return false
    return when (this) {
        InterestPayment.NONE, InterestPayment.MONTHLY -> true
        InterestPayment.QUARTERLY -> day.month == day.month.firstMonthOfQuarter().plus(2)
        InterestPayment.YEARLY -> day.month == Month.DECEMBER
        InterestPayment.AT_MATURITY -> false
    }
}
