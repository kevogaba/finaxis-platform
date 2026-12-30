package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanQuotes
import com.finaxis.platform.lending.domain.LoanReferences
import java.math.BigDecimal
import java.time.LocalDate

/** A charge that fell due with an instalment. */
data class DueLoanCharge(
    val charge: LoanCharge,
    val dueOn: LocalDate,
    val amount: BigDecimal,
) : FallenDue {
    override val event get() = LoanPostingEvent.of(charge)

    override val parts get() = LoanParts(fees = amount)

    override val reference get() = LoanReferences.due(dueOn, charge.code)

    override fun toString(): String = "DueLoanCharge(dueOn=$dueOn)"
}

/** The charges of the instalments that a loan does not bear yet (ADR 0069 N8). Pure. */
object LoanDueCharges {
    /**
     * Those of [schedule] due by [day], the oldest first. [charges] are all of the product's, and
     * [requested] is what a percent is of. The last charge of an instalment is what the others
     * leave of the instalment's own amount, so they always add up to it.
     */
    fun of(
        loan: LoanAccount,
        schedule: List<LoanInstalment>,
        charges: List<LoanCharge>,
        requested: BigDecimal,
        day: LocalDate,
    ): List<DueLoanCharge> {
        val periodic = charges.filter { it.timing == ChargeTiming.PERIODIC }
        return schedule
            .filter { it.isUncharged(loan, day) }
            .flatMap { ofInstalment(it, periodic, requested, loan.currencyCode) }
    }

    /** Whether an instalment of [schedule] due by [day] has charges that [loan] does not bear. */
    fun anyOf(
        loan: LoanAccount,
        schedule: List<LoanInstalment>,
        day: LocalDate,
    ): Boolean = schedule.any { it.isUncharged(loan, day) }

    private fun LoanInstalment.isUncharged(
        loan: LoanAccount,
        day: LocalDate,
    ): Boolean {
        val chargedTo = loan.position.earnings.feesChargedTo ?: loan.terms.disbursedOn
        return dueOn > chargedTo && dueOn <= day && feesDue.signum() > 0
    }

    private fun ofInstalment(
        line: LoanInstalment,
        periodic: List<LoanCharge>,
        requested: BigDecimal,
        currencyCode: String,
    ): List<DueLoanCharge> {
        check(periodic.isNotEmpty()) { "The instalment has charges that the product has not." }
        val scale = LoanAmounts.decimalsOf(currencyCode)
        var left = line.feesDue
        return periodic
            .mapIndexed { index, charge ->
                val amount =
                    if (index == periodic.lastIndex) {
                        left
                    } else {
                        LoanQuotes.chargeOn(requested, charge, scale).min(left)
                    }
                left -= amount
                DueLoanCharge(charge, line.dueOn, amount)
            }.filter { it.amount.signum() > 0 }
    }
}
