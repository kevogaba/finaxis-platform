package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.domain.LoanParts
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Currency

/** What a member has to pay on a loan by a day, and how late the oldest of it is. */
data class LoanDue(
    /** Never more of a part than would clear the loan on that day. */
    val parts: LoanParts,
    /** The due date of the oldest instalment that is not covered; null when all of them are. */
    val pastDueSince: LocalDate?,
    val daysPastDue: Int,
) {
    override fun toString(): String = "LoanDue(daysPastDue=$daysPastDue)"
}

/**
 * The one formula of what is due on a loan (ADR 0069 N10): all that the running schedule asked for
 * up to a day, less all that was settled under it, and never more than what would clear the loan.
 * Pure.
 */
object LoanDues {
    /**
     * What is due on [loan] by [day] under its running [schedule]. [today] is the business date
     * that [loan] is read on. For a later day, the interest and the charges that fall due until
     * then count too.
     */
    fun on(
        loan: LoanAccount,
        schedule: List<LoanInstalment>,
        today: LocalDate,
        day: LocalDate = today,
    ): LoanDue {
        val position = loan.position
        val owed = position.owed
        val asked = schedule.filter { it.dueOn <= day }
        val interest = interestBy(loan, asked, day > today)
        val scheduled =
            if (schedule.none { it.dueOn > day }) {
                owed.principal + interest
            } else {
                (asked.sumOf { it.principalAndInterest } - position.scheduledPaid)
                    .coerceIn(BigDecimal.ZERO, owed.principal + interest)
            }
        // Principal takes what the schedule asked of it; the interest never more than was earned.
        val principalAsked =
            (asked.sumOf { it.principalDue } - position.scheduledPrincipalPaid)
                .coerceIn(BigDecimal.ZERO, minOf(scheduled, owed.principal))
        val interestDue = minOf(scheduled - principalAsked, interest)
        val charges = schedule.filter { it.dueOn > today && it.dueOn <= day }.sumOf { it.feesDue }
        val since =
            if (scheduled.signum() > 0) oldestUnpaid(asked, position.scheduledPaid) else null
        return LoanDue(
            parts =
                LoanParts(
                    principal = scheduled - interestDue,
                    interest = interestDue,
                    fees = owed.fees + charges,
                    penalty = owed.penalty,
                ),
            pastDueSince = since,
            daysPastDue = since?.let { ChronoUnit.DAYS.between(it, day).toInt() } ?: 0,
        )
    }

    /** What is accrued on [loan], at the minor unit of its currency. */
    fun earnedOn(loan: LoanAccount): BigDecimal =
        loan.position.owed.interest
            .setScale(scaleOf(loan.currencyCode), RoundingMode.HALF_EVEN)

    /** The most interest that can be due: what is earned, or will be when a later day comes. */
    private fun interestBy(
        loan: LoanAccount,
        asked: List<LoanInstalment>,
        later: Boolean,
    ): BigDecimal {
        val earned = earnedOn(loan)
        if (!later) return earned
        val position = loan.position
        val paid = position.scheduledPaid - position.scheduledPrincipalPaid
        return maxOf(earned, asked.sumOf { it.interestDue } - paid)
    }

    private fun oldestUnpaid(
        asked: List<LoanInstalment>,
        paid: BigDecimal,
    ): LocalDate? {
        var covered = paid
        return asked
            .firstOrNull {
                covered -= it.principalAndInterest
                covered.signum() < 0
            }?.dueOn ?: asked.lastOrNull()?.dueOn
    }

    private fun scaleOf(currencyCode: String): Int =
        Currency.getInstance(currencyCode).defaultFractionDigits
}

/** What an instalment asks for besides its charges. */
val LoanInstalment.principalAndInterest: BigDecimal get() = principalDue + interestDue
