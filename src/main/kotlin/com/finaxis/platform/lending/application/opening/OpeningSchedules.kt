package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.DueDates
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanQuotes
import com.finaxis.platform.lending.domain.LoanSchedule
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.ScheduleBasis
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** The first schedule of an old loan (ADR 0069 N17). Pure. */
object OpeningSchedules {
    /**
     * The schedule of [loan] from [openingDate] on: one instalment for all that is overdue, then
     * those that are left, worked out under [terms] at the loan's own rate. The first of these
     * also asks for the interest that is accrued and not overdue. Null when so little is left that
     * so many instalments can't share it.
     */
    fun of(
        loan: OldLoan,
        terms: LoanTerms,
        currencyCode: String,
        openingDate: LocalDate,
    ): List<LoanInstalment>? {
        // Its grace is over: the instalments are numbered beyond it.
        val passed = maxOf(terms.repayment.principalGrace, terms.repayment.interestGrace)
        val overdue = overdueOf(loan, passed + 1)
        val from = passed + overdue.size
        val rest = restOf(loan, terms, currencyCode, openingDate) ?: return null
        return overdue + rest.map { it.copy(number = from + it.number) }
    }

    private fun overdueOf(
        loan: OldLoan,
        number: Int,
    ): List<LoanInstalment> =
        loan.overdue.since
            ?.let {
                LoanInstalment(
                    number = number,
                    periodFrom = loan.disbursedOn,
                    dueOn = it,
                    principalDue = loan.overdue.principal,
                    interestDue = loan.overdue.interest,
                    feesDue = BigDecimal.ZERO,
                    interestEarned = BigDecimal.ZERO,
                )
            }.let(::listOfNotNull)

    private fun restOf(
        loan: OldLoan,
        terms: LoanTerms,
        currencyCode: String,
        openingDate: LocalDate,
    ): List<LoanInstalment>? {
        val next = loan.remaining.nextDueOn ?: return emptyList()
        val scale = LoanAmounts.decimalsOf(currencyCode)
        val accrued =
            (loan.owed.interest - loan.overdue.interest).setScale(scale, RoundingMode.HALF_EVEN)
        val lines =
            LoanSchedule.of(
                ScheduleBasis(
                    principal = loan.owed.principal - loan.overdue.principal,
                    interest = terms.at(loan.annualRate).interest,
                    periods =
                        DueDates.following(
                            terms.repayment,
                            loan.disbursedOn,
                            // The opening date is the last day the old books worked out.
                            from = openingDate.plusDays(1),
                            next = next,
                            instalments = loan.remaining.count,
                        ),
                    principalGrace = 0,
                    interestGrace = 0,
                    roundingStep = terms.repayment.roundingStep,
                    scale = scale,
                    flatOn = loan.originalPrincipal,
                ),
            )
        val charges = chargesOf(loan, terms, scale)
        return lines?.map { line ->
            LoanInstalment(
                number = line.number,
                // One due on the very next day has no day of its own, but a period is never empty.
                periodFrom = minOf(line.period.from, line.period.dueOn.minusDays(1)),
                dueOn = line.period.dueOn,
                principalDue = line.principalDue,
                interestDue = line.interestDue + if (line.number == 1) accrued else BigDecimal.ZERO,
                feesDue = charges,
                interestEarned = line.interestEarned,
            )
        }
    }

    private fun chargesOf(
        loan: OldLoan,
        terms: LoanTerms,
        scale: Int,
    ): BigDecimal =
        terms.charges
            .filter { it.timing == ChargeTiming.PERIODIC }
            .sumOf { LoanQuotes.chargeOn(loan.originalPrincipal, it, scale) }
}
