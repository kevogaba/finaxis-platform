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
        val terms = termsOn(day) ?: return BigDecimal.ZERO
        return terms.dayCount.interestOn(day, terms.yearlyOf(balance))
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
}

private const val SCALE = 6
private const val DAYS_IN_YEAR = 365
private const val DAYS_IN_BANK_YEAR = 360
private val PERCENT = BigDecimal(100)

/** What [balance] earns in a year by the rate table, times a hundred. */
private fun DepositTerms.yearlyOf(balance: BigDecimal): BigDecimal =
    when {
        rateTiers.isEmpty() || balance.signum() <= 0 || balance < minimumInterestBalance -> {
            BigDecimal.ZERO
        }

        tierMethod == TierMethod.SLICE -> {
            rateTiers.withIndex().sumOf { (index, tier) ->
                val top = rateTiers.getOrNull(index + 1)?.from ?: balance
                (balance.min(top) - tier.from).max(BigDecimal.ZERO) * tier.rate
            }
        }

        else -> {
            balance * rateTiers.last { it.from <= balance }.rate
        }
    }

/**
 * The one rate a year that [principal] earns by the rate table: what a term is placed at, and
 * keeps whatever the product states later (ADR 0068 N5).
 */
fun DepositTerms.ratePercentOf(principal: BigDecimal): BigDecimal =
    if (principal.signum() <= 0) {
        BigDecimal.ZERO
    } else {
        yearlyOf(principal).divide(principal, SCALE, RoundingMode.HALF_EVEN)
    }

/** The part of [yearly], which is times a hundred, that belongs to [day]. */
private fun DayCount.interestOn(
    day: LocalDate,
    yearly: BigDecimal,
): BigDecimal {
    val basis =
        when (this) {
            DayCount.ACTUAL_365 -> DAYS_IN_YEAR
            DayCount.ACTUAL_360 -> DAYS_IN_BANK_YEAR
            DayCount.ACTUAL_ACTUAL -> Year.of(day.year).length()
        }
    return yearly.divide(PERCENT * BigDecimal(basis), SCALE, RoundingMode.HALF_EVEN)
}

/** A term as it earns: from [from] until the day before [until], or on while that is open. */
data class EarningTerm(
    val principal: BigDecimal,
    val ratePercent: BigDecimal,
    val dayCount: DayCount,
    val from: LocalDate,
    val until: LocalDate?,
) {
    /** What the term earns on the days of [first] to [last] that are its own. */
    fun between(
        first: LocalDate,
        last: LocalDate,
    ): BigDecimal =
        generateSequence(maxOf(first, from)) { it.plusDays(1) }
            .takeWhile { it <= last && (until == null || it < until) }
            .sumOf { dayCount.interestOn(it, principal * ratePercent) }

    override fun toString(): String = "EarningTerm(from=$from)"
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
