package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** One instalment (ADR 0069 N6). */
data class ScheduleLine(
    val number: Int,
    val period: LoanPeriod,
    val principalDue: BigDecimal,
    /** What the member pays of the interest with this instalment. */
    val interestDue: BigDecimal,
    /** What the period earns: not the same in interest grace, and just after it (N7). */
    val interestEarned: BigDecimal,
    /** The principal left once this instalment is paid. */
    val principalAfter: BigDecimal,
) {
    override fun toString(): String = "ScheduleLine(number=$number)"
}

/** What a schedule is worked out from. */
data class ScheduleBasis(
    val principal: BigDecimal,
    val interest: InterestTerms,
    /** One for each instalment, each starting when the one before ends. */
    val periods: List<LoanPeriod>,
    /** The first instalments that pay no principal. */
    val principalGrace: Int,
    /** The first instalments that pay nothing. */
    val interestGrace: Int,
    /** What the equal instalment, or the equal part of the principal, is a multiple of. */
    val roundingStep: BigDecimal,
    /** The decimals of the currency. */
    val scale: Int,
    /**
     * What the flat interest is worked out on, each period by its own days, for a loan that was
     * already partly paid back; null for the [principal], in equal parts.
     */
    val flatOn: BigDecimal? = null,
) {
    override fun toString(): String = "ScheduleBasis(instalments=${periods.size})"
}

/**
 * The one place that works out a repayment schedule (ADR 0069 N6): the calculator, the offer, the
 * payout and every later schedule ask it. Interest is worked out for each period from the days in
 * it and rounded once, to the currency's decimals. The equal instalment, or the equal part of the
 * principal, is a multiple of the rounding step, and the last instalment takes the rest, so the
 * lines always add up to the principal and to the interest earned.
 */
object LoanSchedule {
    private val HUNDRED = BigDecimal(100)

    /**
     * The lines of [basis], or null when the principal is too small for so many instalments of so
     * coarse a step.
     */
    fun of(basis: ScheduleBasis): List<ScheduleLine>? =
        // Rounding up may pay a small loan off too early; rounding down never does.
        linesOf(basis, RoundingMode.HALF_UP) ?: linesOf(basis, RoundingMode.DOWN)

    private fun linesOf(
        basis: ScheduleBasis,
        rounding: RoundingMode,
    ): List<ScheduleLine>? {
        val last = basis.periods.lastIndex
        val grace =
            if (basis.interest.method == InterestMethod.BULLET) last else basis.principalGrace
        val part = equalPart(basis, grace, rounding)
        var left = basis.principal
        var unpaid = BigDecimal.ZERO
        val lines =
            basis.periods.mapIndexed { index, period ->
                val earned = earned(basis, index, left)
                val principal =
                    when {
                        index == last -> left
                        index < grace -> BigDecimal.ZERO
                        basis.interest.method.equalInstalments -> part - earned
                        else -> part
                    }
                left -= principal
                unpaid += earned
                val interestDue = if (index < basis.interestGrace) BigDecimal.ZERO else unpaid
                unpaid -= interestDue
                ScheduleLine(
                    number = index + 1,
                    period = period,
                    principalDue = principal.setScale(basis.scale),
                    interestDue = interestDue.setScale(basis.scale),
                    interestEarned = earned,
                    principalAfter = left.setScale(basis.scale),
                )
            }
        return lines.takeIf { all ->
            all.drop(grace).all { it.principalDue.signum() > 0 }
        }
    }

    /** What the period at [index] earns while [left] of the principal is still owed. */
    private fun earned(
        basis: ScheduleBasis,
        index: Int,
        left: BigDecimal,
    ): BigDecimal {
        val interest = basis.interest
        val period = basis.periods[index]
        if (interest.method != InterestMethod.FLAT) {
            return interest.dayCount
                .partOfYear(period.from, period.dueOn)
                .interestOn(left, interest.annualRate, basis.scale)
        }
        if (basis.flatOn != null) return flatOf(basis, basis.flatOn, period)
        val whole = flatInterest(basis)
        val equal = whole.divide(BigDecimal(basis.periods.size), basis.scale, RoundingMode.DOWN)
        return if (index == basis.periods.lastIndex) {
            whole - equal * BigDecimal(index)
        } else {
            equal
        }
    }

    private fun flatInterest(basis: ScheduleBasis): BigDecimal =
        if (basis.flatOn == null) {
            val whole = LoanPeriod(basis.periods.first().from, basis.periods.last().dueOn)
            flatOf(basis, basis.principal, whole)
        } else {
            basis.periods.sumOf { flatOf(basis, basis.flatOn, it) }
        }

    private fun flatOf(
        basis: ScheduleBasis,
        on: BigDecimal,
        period: LoanPeriod,
    ): BigDecimal =
        basis.interest.dayCount
            .partOfYear(period.from, period.dueOn)
            .interestOn(on, basis.interest.annualRate, basis.scale)

    /** The equal instalment of a method that has one, else the equal part of the principal. */
    private fun equalPart(
        basis: ScheduleBasis,
        grace: Int,
        rounding: RoundingMode,
    ): BigDecimal {
        val paying = BigDecimal(basis.periods.size - grace)
        val exact =
            when (basis.interest.method) {
                InterestMethod.FLAT -> {
                    val periods = BigDecimal(basis.periods.size)
                    basis.principal.divide(paying, MathContext.DECIMAL128) +
                        flatInterest(basis).divide(periods, MathContext.DECIMAL128)
                }

                InterestMethod.REDUCING_ANNUITY -> {
                    annuity(basis, grace)
                }

                InterestMethod.REDUCING_EQUAL_PRINCIPAL, InterestMethod.BULLET -> {
                    basis.principal.divide(paying, MathContext.DECIMAL128)
                }
            }
        val steps = exact.divide(basis.roundingStep, MathContext.DECIMAL128)
        return steps.setScale(0, rounding) * basis.roundingStep
    }

    /**
     * The instalment that, paid at the end of every period after the first [grace], is worth the
     * principal today at the interest of those very periods.
     */
    private fun annuity(
        basis: ScheduleBasis,
        grace: Int,
    ): BigDecimal {
        var worth = BigDecimal.ONE
        var worths = BigDecimal.ZERO
        basis.periods.drop(grace).forEach { period ->
            val part = basis.interest.dayCount.partOfYear(period.from, period.dueOn)
            val rate =
                (basis.interest.annualRate * BigDecimal(part.parts))
                    .divide(HUNDRED * BigDecimal(part.basis), MathContext.DECIMAL128)
            worth = worth.divide(BigDecimal.ONE + rate, MathContext.DECIMAL128)
            worths = worths.add(worth, MathContext.DECIMAL128)
        }
        return basis.principal.divide(worths, MathContext.DECIMAL128)
    }
}
