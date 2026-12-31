package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Something the member pays, and when. */
data class LoanPayment(
    val on: LocalDate,
    val amount: BigDecimal,
) {
    override fun toString(): String = "LoanPayment(on=$on)"
}

/**
 * What a loan really costs a year, with every charge (ADR 0069 N4): the yearly rate at which all
 * the payments are worth, on the day of the payout, just what the member gets.
 */
object EffectiveRate {
    private const val DAYS_IN_YEAR = 365
    private const val PERCENT_SCALE = 2
    private val CONTEXT = MathContext.DECIMAL64
    private val CLOSE = BigDecimal("1E-13")
    private val HUNDRED = BigDecimal(100)

    /**
     * The rate in percent for [received] on [from] and [payments] after it, which add up to no
     * less than was received.
     */
    fun percentOf(
        received: BigDecimal,
        from: LocalDate,
        payments: List<LoanPayment>,
    ): BigDecimal {
        val terms = payments.map { days(from, it.on) to it.amount }
        // What a shilling of tomorrow is worth today. Newton's steps from 1 only ever go down to
        // the answer, because the worth of the payments grows faster and faster with it.
        var worth = BigDecimal.ONE
        do {
            val step = step(worth, received, terms)
            worth = worth.subtract(step, CONTEXT)
        } while (step > CLOSE)
        val worthOfYear = worth.pow(DAYS_IN_YEAR, CONTEXT)
        return (BigDecimal.ONE.divide(worthOfYear, MathContext.DECIMAL64) - BigDecimal.ONE)
            .multiply(HUNDRED)
            .setScale(PERCENT_SCALE, RoundingMode.HALF_UP)
    }

    private fun step(
        worth: BigDecimal,
        received: BigDecimal,
        terms: List<Pair<Int, BigDecimal>>,
    ): BigDecimal {
        var value = -received
        var slope = BigDecimal.ZERO
        terms.forEach { (days, amount) ->
            val before = amount.multiply(worth.pow(days - 1, CONTEXT), CONTEXT)
            value = value.add(before.multiply(worth, CONTEXT), CONTEXT)
            slope = slope.add(before.multiply(BigDecimal(days), CONTEXT), CONTEXT)
        }
        return value.divide(slope, MathContext.DECIMAL64)
    }

    private fun days(
        from: LocalDate,
        until: LocalDate,
    ): Int = ChronoUnit.DAYS.between(from, until).toInt()
}
