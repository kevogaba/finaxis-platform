package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.InterestTerms
import com.finaxis.platform.lending.domain.LateInterest
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.partOfYear
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** How far the interest and the charges of a loan are worked out (`loan_balance`). */
data class LoanEarnings(
    /** The last day whose interest it holds; null before the first. */
    val accruedTo: LocalDate? = null,
    /** What its accrued interest gained or lost that no daily run has counted yet. */
    val ahead: BigDecimal = BigDecimal.ZERO,
    /** The due date up to which the charges of its instalments are charged. */
    val feesChargedTo: LocalDate? = null,
    /** The day up to which its penalties are worked out; null before the first. */
    val penalisedTo: LocalDate? = null,
    /** From this day on it earns nothing. */
    val suspendedFrom: LocalDate? = null,
    /** Set while it is delinquent. */
    val delinquency: LoanDelinquency? = null,
) {
    override fun toString(): String = "LoanEarnings(accruedTo=$accruedTo)"
}

/** That a loan is delinquent, and what the limit on what it may still earn goes by. */
data class LoanDelinquency(
    val since: LocalDate,
    /** Everything that was owed when it became delinquent. */
    val owedThen: BigDecimal,
    /** The interest and the penalties since. */
    val chargedSince: BigDecimal,
) {
    /** What it may still cost where the law limits that. */
    val left: BigDecimal get() = (owedThen - chargedSince).max(BigDecimal.ZERO)

    override fun toString(): String = "LoanDelinquency(since=$since)"
}

/** What the market's law says of a delinquent loan (ADR 0069 N7). */
data class DelinquencyRule(
    /** The days in arrears that make a loan delinquent. */
    val afterDays: Long,
    /** Whether it may cost no more after that than what was owed then. */
    val capped: Boolean,
)

/**
 * What the interest of a loan is worked out from. [rule] is asked for only once something is late,
 * so a loan that is paid on time does not depend on it.
 */
data class AccrualBasis(
    val schedule: List<LoanInstalment>,
    val interest: InterestTerms,
    val rule: Lazy<DelinquencyRule>,
    /** Charges that fell due and that the loan does not bear yet. */
    val pending: List<DueLoanCharge> = emptyList(),
) {
    /** All that is owed on [day], whether or not its charges reached [loan] in time. */
    fun owedOn(
        loan: LoanAccount,
        day: LocalDate,
    ): BigDecimal =
        loan.position.owed.total + pending.filter { it.dueOn <= day }.sumOf { it.amount }

    override fun toString(): String = "AccrualBasis(instalments=${schedule.size})"
}

/**
 * The one formula of what a loan earns (ADR 0069 N7), day by day. Every act on a loan first brings
 * it up to the day before, and so does the daily run, so the principal it now has is the one that
 * every day still to be worked out had. Pure.
 */
object LoanAccrual {
    private const val SCALE = 6

    /** Enough decimals that rounding again to whole minor units changes nothing. */
    private const val EXACT = 20

    /** [loan] with the interest of every day up to and with [day], and what is due after it. */
    fun through(
        loan: LoanAccount,
        basis: AccrualBasis,
        day: LocalDate,
    ): LoanAccount {
        val first =
            loan.position.earnings.accruedTo
                ?.plusDays(1) ?: loan.terms.disbursedOn
        if (loan.status != LoanStatus.ACTIVE || first > day) return loan
        val earned =
            generateSequence(first) { it.plusDays(1) }
                .takeWhile { it <= day }
                .fold(loan) { at, on -> afterDay(at, basis, on) }
        val due = LoanDues.on(earned, basis.schedule, day.plusDays(1))
        return earned.copy(
            position =
                earned.position.copy(
                    principalDue = due.parts.principal,
                    interestDue = due.parts.interest,
                    pastDueSince = due.pastDueSince,
                    daysPastDue = due.daysPastDue,
                ),
        )
    }

    /**
     * What [principal], paid out on [from] and taken back on [until], had earned on [loan]: all
     * that is accrued when it leaves no principal. It earned nothing since the loan was stopped.
     */
    fun givenBack(
        loan: LoanAccount,
        interest: InterestTerms,
        principal: BigDecimal,
        from: LocalDate,
        until: LocalDate,
    ): BigDecimal {
        val owed = loan.position.owed
        if (principal >= owed.principal) return owed.interest
        val stopped = loan.position.earnings.suspendedFrom
        val end = if (stopped != null && stopped < until) maxOf(from, stopped) else until
        return interest.dayCount
            .partOfYear(from, end)
            .interestOn(principal, loan.terms.annualRate, SCALE)
            .min(owed.interest)
    }

    private fun afterDay(
        loan: LoanAccount,
        basis: AccrualBasis,
        day: LocalDate,
    ): LoanAccount {
        val position = loan.position
        val delinquency = delinquencyOn(loan, basis, day)
        val gain = gainOn(loan, basis, day).atMost(leftToCharge(delinquency, basis))
        return loan.copy(
            position =
                position.copy(
                    owed = position.owed.copy(interest = position.owed.interest + gain),
                    earnings =
                        position.earnings.copy(
                            accruedTo = day,
                            ahead = position.earnings.ahead + gain,
                            delinquency =
                                delinquency?.let {
                                    val charged = (it.chargedSince + gain).max(BigDecimal.ZERO)
                                    it.copy(chargedSince = charged)
                                },
                        ),
                ),
        )
    }

    /** A loan is delinquent from the day the rule says until nothing of it is late any more. */
    private fun delinquencyOn(
        loan: LoanAccount,
        basis: AccrualBasis,
        day: LocalDate,
    ): LoanDelinquency? {
        val due = LoanDues.on(loan, basis.schedule, day)
        if (due.pastDueSince == null) return null
        return loan.position.earnings.delinquency
            ?: LoanDelinquency(day, basis.owedOn(loan, day), BigDecimal.ZERO)
                .takeIf { due.daysPastDue >= basis.rule.value.afterDays }
    }

    private fun leftToCharge(
        delinquency: LoanDelinquency?,
        basis: AccrualBasis,
    ): BigDecimal? =
        delinquency
            ?.takeIf { basis.rule.value.capped }
            ?.left

    private fun gainOn(
        loan: LoanAccount,
        basis: AccrualBasis,
        day: LocalDate,
    ): BigDecimal {
        val stopped =
            loan.position.earnings.suspendedFrom
                ?.let { it <= day } ?: false
        val period = basis.schedule.lastOrNull { it.periodFrom <= day }
        val interest = basis.interest
        return when {
            stopped || loan.position.owed.principal
                .signum() == 0 -> BigDecimal.ZERO

            period == null -> BigDecimal.ZERO

            interest.followsSchedule -> scheduled(period, day)

            else -> onBalance(loan, interest, period, day)
        }
    }

    /** An equal part of what the period earns; nothing once the last one is over. */
    private fun scheduled(
        period: LoanInstalment,
        day: LocalDate,
    ): BigDecimal {
        val days = ChronoUnit.DAYS.between(period.periodFrom, period.dueOn)
        val past = ChronoUnit.DAYS.between(period.periodFrom, day)
        if (past >= days) return BigDecimal.ZERO

        fun earnedAfter(count: Long): BigDecimal =
            (period.interestEarned * BigDecimal(count))
                .divide(BigDecimal(days), SCALE, RoundingMode.HALF_EVEN)

        return earnedAfter(past + 1) - earnedAfter(past)
    }

    /**
     * The difference between what the principal has earned since the start of the period with and
     * without the day, so that the days add up to the period. When the period ends, the loan's
     * interest is a whole amount again: what the schedule says, if it was paid on time.
     */
    private fun onBalance(
        loan: LoanAccount,
        interest: InterestTerms,
        period: LoanInstalment,
        day: LocalDate,
    ): BigDecimal {
        // After the last due date the interest goes on from there.
        val from = if (day >= period.dueOn) period.dueOn else period.periodFrom

        fun earnedUntil(
            until: LocalDate,
            scale: Int,
        ): BigDecimal =
            interest.dayCount
                .partOfYear(from, until)
                .interestOn(loan.position.owed.principal, loan.terms.annualRate, scale)

        val before = earnedUntil(day, SCALE)
        val next = day.plusDays(1)
        if (next != period.dueOn) return earnedUntil(next, SCALE) - before
        // Rounded once, on what is really accrued.
        val whole = LoanAmounts.decimalsOf(loan.currencyCode)
        val accrued = loan.position.owed.interest
        return (accrued + earnedUntil(next, EXACT) - before)
            .setScale(whole, RoundingMode.HALF_EVEN) - accrued
    }

    private val InterestTerms.followsSchedule: Boolean
        get() = method == InterestMethod.FLAT || late == LateInterest.AS_SCHEDULED
}

private fun BigDecimal.atMost(limit: BigDecimal?): BigDecimal =
    if (limit == null) this else min(limit)
