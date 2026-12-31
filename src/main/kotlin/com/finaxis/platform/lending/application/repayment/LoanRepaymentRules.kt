package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.lending.application.accounts.DueLoanCharge
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanDues
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.principalAndInterest
import com.finaxis.platform.lending.application.payout.LoanSchedules
import com.finaxis.platform.lending.application.payout.RunningDebt
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.LoanComponent
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanQuotes
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.PrepaymentMode
import com.finaxis.platform.lending.domain.QuotedCharge
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth

/** A running loan with everything a repayment of it goes by. */
data class RepayableLoan(
    val loan: LoanAccount,
    val terms: LoanTerms,
    /** The instalments of its running schedule. */
    val schedule: List<LoanInstalment>,
    /** The codes of the charges for clearing it early that it already bears. */
    val chargesTaken: Set<String>,
    val today: LocalDate,
    /** The charges that are due and that no movement of the loan holds yet. */
    val pending: List<DueLoanCharge> = emptyList(),
) {
    override fun toString(): String = "RepayableLoan(id=${loan.id})"
}

/** What clears a loan on a day. */
data class LoanClearance(
    val on: LocalDate,
    /** What is owed, the interest at the currency's minor unit. */
    val owed: LoanParts,
    /** What clearing it before the last instalment costs. */
    val charges: List<QuotedCharge>,
) {
    /** What the member pays. */
    val total: BigDecimal get() = owed.total + charges.sumOf { it.amount }

    override fun toString(): String = "LoanClearance(on=$on)"
}

/** What one repayment does to a loan. */
data class RepaymentPlan(
    /** The charges it brings with it, which are added to the loan first. */
    val charges: List<QuotedCharge>,
    /** What it pays of each part; together the amount paid. */
    val parts: LoanParts,
    /** What is left of a cent of interest, or was missing to one, when the loan is cleared. */
    val interestAdjustment: BigDecimal?,
    /** The schedule for what is left after an early repayment; null when the running one stays. */
    val schedule: List<LoanInstalment>?,
) {
    override fun toString(): String = "RepaymentPlan([redacted])"
}

/** How a repayment is divided and what it changes (ADR 0069 N10). Pure. */
object LoanRepaymentRules {
    private const val INSTALMENTS_FOR_CHARGE = 2

    /** What clears [of] today. */
    fun clearanceOf(of: RepayableLoan): LoanClearance {
        val loan = of.loan
        val owed = loan.position.owed
        val early = of.schedule.count { it.dueOn > of.today } >= INSTALMENTS_FOR_CHARGE
        val interest = LoanDues.earnedOn(loan)
        val charges =
            of.terms.charges
                .filter { early && it.timing == ChargeTiming.AT_PAYOFF }
                .filter { it.code !in of.chargesTaken }
                .map { QuotedCharge(it, LoanQuotes.chargeOn(owed.principal, it, interest.scale())) }
                .filter { it.amount.signum() > 0 }
        return LoanClearance(of.today, owed.copy(interest = interest), charges)
    }

    /**
     * What [amount] pays of [of], or null when it is more than clears the loan. Money for all that
     * is owed also brings the charge for clearing early, whether or not it is enough for that too.
     */
    fun planOf(
        of: RepayableLoan,
        amount: BigDecimal,
    ): RepaymentPlan? {
        val clearance = clearanceOf(of)
        if (amount > clearance.total) return null
        val charges = clearance.charges.takeIf { amount >= clearance.owed.total }.orEmpty()
        val owed = clearance.owed + LoanParts(fees = charges.sumOf { it.amount })
        if (amount.compareTo(owed.total) == 0) {
            val rounding = owed.interest - of.loan.position.owed.interest
            return RepaymentPlan(charges, owed, rounding.takeIf { it.signum() != 0 }, null)
        }
        val parts = divide(of, owed, amount)
        return RepaymentPlan(charges, parts, null, nextSchedule(of, parts))
    }

    /** By the product's order; what is left after it goes to interest and then to principal. */
    private fun divide(
        of: RepayableLoan,
        owed: LoanParts,
        amount: BigDecimal,
    ): LoanParts {
        val accrued = of.loan.position.owed.interest
        // Never a part of a cent more than was earned.
        val interest = accrued.setScale(owed.interest.scale(), RoundingMode.DOWN)
        val due = LoanDues.on(of.loan, of.schedule, of.today).parts
        var left = amount
        val taken = LoanComponent.entries.associateWithTo(mutableMapOf()) { BigDecimal.ZERO }

        fun take(
            component: LoanComponent,
            most: BigDecimal,
        ) {
            val part = minOf(left, most - taken.getValue(component))
            taken[component] = taken.getValue(component) + part
            left -= part
        }
        of.terms.repayment.allocationOrder.forEach {
            when (it) {
                LoanComponent.PENALTY -> take(it, owed.penalty)
                LoanComponent.FEE -> take(it, owed.fees)
                LoanComponent.INTEREST -> take(it, interest)
                LoanComponent.PRINCIPAL -> take(it, due.principal)
            }
        }
        take(LoanComponent.INTEREST, interest)
        take(LoanComponent.PRINCIPAL, owed.principal)
        check(left.signum() == 0) { "A repayment was not divided whole." }
        return LoanParts(
            principal = taken.getValue(LoanComponent.PRINCIPAL),
            interest = taken.getValue(LoanComponent.INTEREST),
            fees = taken.getValue(LoanComponent.FEE),
            penalty = taken.getValue(LoanComponent.PENALTY),
        )
    }

    /**
     * The schedule after [parts] were paid, when they are more than the next instalment and all of
     * the month ask for. Less than that only counts towards those.
     */
    private fun nextSchedule(
        of: RepayableLoan,
        parts: LoanParts,
    ): List<LoanInstalment>? {
        val left = of.schedule.filter { it.dueOn > of.today }
        if (left.size < 2 || !isEarly(of, parts, left.first().dueOn)) return null
        val position = of.loan.position
        val debt =
            RunningDebt(
                position.owed.principal - parts.principal,
                position.owed.interest - parts.interest,
                of.loan.currencyCode,
            )

        fun over(instalments: Int) =
            LoanSchedules.rest(of.terms, left.take(instalments), debt, of.today)

        fun mostThatWork() = (left.size downTo 1).firstNotNullOfOrNull(::over)
        val keepsTerm =
            of.terms.repayment.prepaymentMode == PrepaymentMode.REDUCE_INSTALMENT ||
                of.terms.interest.method == InterestMethod.BULLET
        if (keepsTerm) return mostThatWork()
        // The fewest instalments of which none is more than the member pays now.
        val largest = of.schedule.maxOf { it.principalAndInterest }
        val least = debt.principal.divide(largest, 0, RoundingMode.CEILING).toInt()
        return (least.coerceAtLeast(1)..left.size)
            .asSequence()
            .mapNotNull(::over)
            .firstOrNull { made -> made.all { it.principalAndInterest <= largest } }
            ?: mostThatWork()
    }

    /** Whether [parts] are more than the instalment [next] and all of the month ask for. */
    private fun isEarly(
        of: RepayableLoan,
        parts: LoanParts,
        next: LocalDate,
    ): Boolean {
        val until = maxOf(next, YearMonth.from(of.today).atEndOfMonth())
        val asked = of.schedule.filter { it.dueOn <= until }.sumOf { it.principalAndInterest }
        return of.loan.position.scheduledPaid + parts.principal + parts.interest > asked
    }
}
