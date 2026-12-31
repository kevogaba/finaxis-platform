package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.domain.DueDates
import com.finaxis.platform.lending.domain.LoanPeriod
import com.finaxis.platform.lending.domain.LoanQuote
import com.finaxis.platform.lending.domain.LoanSchedule
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.ScheduleBasis
import com.finaxis.platform.lending.domain.ScheduleLine
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.Currency

/** What is owed on a running loan when it gets a schedule for the instalments that are left. */
data class RunningDebt(
    val principal: BigDecimal,
    /** The interest it earned and nobody paid yet. */
    val accrued: BigDecimal,
    val currencyCode: String,
) {
    override fun toString(): String = "RunningDebt([redacted])"
}

/** The schedules a loan gets from its payouts (ADR 0069 N6, N13). Pure. */
object LoanSchedules {
    /**
     * The first schedule of a loan of which [principal] is paid out on the day of [quote], or null
     * when that is too little for so many instalments.
     */
    fun first(
        terms: LoanTerms,
        quote: LoanQuote,
        principal: BigDecimal,
        currencyCode: String,
    ): List<LoanInstalment>? {
        val request = quote.request
        return LoanSchedule
            .of(
                ScheduleBasis(
                    principal = principal,
                    interest = terms.interest,
                    periods =
                        DueDates.of(terms.repayment, request.paidOutOn, request.instalments),
                    principalGrace = terms.repayment.principalGrace,
                    interestGrace = terms.repayment.interestGrace,
                    roundingStep = terms.repayment.roundingStep,
                    scale = scaleOf(currencyCode),
                ),
            )?.map { it.toInstalment(it.number, quote.feesOf(it)) }
    }

    /**
     * The schedule of [debt] over the instalments of [running] that are due after [today], on
     * their dates and under their numbers, or null when none is left or the debt is too little for
     * them. The first of them that pays interest also asks for what is accrued already.
     */
    fun rest(
        terms: LoanTerms,
        running: List<LoanInstalment>,
        debt: RunningDebt,
        today: LocalDate,
    ): List<LoanInstalment>? {
        val left = running.filter { it.dueOn > today }
        if (left.isEmpty() || debt.principal.signum() <= 0) return null
        val passed = left.first().number - 1
        val last = left.size - 1
        val interestGrace = (terms.repayment.interestGrace - passed).coerceIn(0, last)
        val scale = scaleOf(debt.currencyCode)
        return LoanSchedule
            .of(
                ScheduleBasis(
                    principal = debt.principal,
                    interest = terms.interest,
                    periods =
                        left.mapIndexed { index, line ->
                            LoanPeriod(if (index == 0) today else line.periodFrom, line.dueOn)
                        },
                    principalGrace = (terms.repayment.principalGrace - passed).coerceIn(0, last),
                    interestGrace = interestGrace,
                    roundingStep = terms.repayment.roundingStep,
                    scale = scale,
                ),
            )?.mapIndexed { index, line ->
                val old = left[index]
                val made = line.toInstalment(old.number, old.feesDue)
                if (index == interestGrace) made.withAccrued(debt) else made
            }
    }

    /**
     * The schedule of [debt] over the instalments of [quote], numbered after the [passed] ones, or
     * null when it is too little for them. The first one also asks for what is accrued already.
     */
    fun anew(
        terms: LoanTerms,
        quote: LoanQuote,
        debt: RunningDebt,
        passed: Int,
    ): List<LoanInstalment>? {
        if (debt.principal.signum() <= 0) return null
        val request = quote.request
        return LoanSchedule
            .of(
                ScheduleBasis(
                    principal = debt.principal,
                    interest = terms.interest,
                    periods =
                        DueDates.of(terms.repayment, request.paidOutOn, request.instalments),
                    principalGrace = 0,
                    interestGrace = 0,
                    roundingStep = terms.repayment.roundingStep,
                    scale = scaleOf(debt.currencyCode),
                ),
            )?.mapIndexed { index, line ->
                val made = line.toInstalment(passed + line.number, quote.feesOf(line))
                if (index == 0) made.withAccrued(debt) else made
            }
    }

    private fun LoanInstalment.withAccrued(debt: RunningDebt): LoanInstalment {
        val accrued = debt.accrued.setScale(scaleOf(debt.currencyCode), RoundingMode.HALF_EVEN)
        return copy(interestDue = interestDue + accrued)
    }

    private fun ScheduleLine.toInstalment(
        number: Int,
        fees: BigDecimal,
    ) = LoanInstalment(
        number = number,
        periodFrom = period.from,
        dueOn = period.dueOn,
        principalDue = principalDue,
        interestDue = interestDue,
        feesDue = fees,
        interestEarned = interestEarned,
    )

    private fun scaleOf(currencyCode: String): Int =
        Currency.getInstance(currencyCode).defaultFractionDigits
}
