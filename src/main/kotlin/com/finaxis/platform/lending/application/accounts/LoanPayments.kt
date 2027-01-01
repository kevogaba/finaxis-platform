package com.finaxis.platform.lending.application.accounts

import java.math.BigDecimal
import java.time.LocalDate

/** The next instalment of a loan that still asks for money. */
data class NextLoanPayment(
    val dueOn: LocalDate,
    /** What is left to pay of it, with the charges that fall due with it. */
    val amount: BigDecimal,
) {
    override fun toString(): String = "NextLoanPayment(dueOn=$dueOn)"
}

/** How far the payments of a running loan are. */
data class LoanPayments(
    /** How many instalments of the running schedule are paid in full. */
    val paid: Int,
    /** How many the running schedule has. */
    val scheduled: Int,
    /** Null once nothing of the schedule is left to fall due. */
    val next: NextLoanPayment?,
) {
    /** Works them out. */
    companion object {
        /**
         * How far [loan] is under its running [schedule] on [today]. What is late is not in the
         * next payment: that is an instalment of today or later, less what was paid ahead for it.
         */
        fun of(
            loan: LoanAccount,
            schedule: List<LoanInstalment>,
            today: LocalDate,
        ): LoanPayments {
            val asked =
                schedule.runningFold(BigDecimal.ZERO) { sum, line ->
                    sum + line.principalAndInterest
                }
            val late = LoanDues.on(loan, schedule, today, today.minusDays(1)).parts.total
            return LoanPayments(
                paid = asked.drop(1).count { it <= loan.position.scheduledPaid },
                scheduled = schedule.size,
                next =
                    schedule
                        .asSequence()
                        .filter { it.dueOn >= today }
                        .map {
                            val due = dueBy(loan, schedule, today, it) - late
                            NextLoanPayment(it.dueOn, due + feesToday(loan, it, today))
                        }.firstOrNull { it.amount.signum() > 0 },
            )
        }

        /**
         * What is left of the charges of [instalment] when it falls due on [today]: the loan may
         * bear them already, so they are in what is late too. What is paid settles the oldest
         * first, so what is left of them is never more than all that is owed in fees.
         */
        private fun feesToday(
            loan: LoanAccount,
            instalment: LoanInstalment,
            today: LocalDate,
        ): BigDecimal {
            val charged =
                loan.position.earnings.feesChargedTo
                    ?.let { it >= today } == true
            return when {
                instalment.dueOn != today -> BigDecimal.ZERO
                charged -> instalment.feesDue.min(loan.position.owed.fees)
                else -> instalment.feesDue
            }
        }

        private fun dueBy(
            loan: LoanAccount,
            schedule: List<LoanInstalment>,
            today: LocalDate,
            instalment: LoanInstalment,
        ): BigDecimal = LoanDues.on(loan, schedule, today, instalment.dueOn).parts.total
    }
}
