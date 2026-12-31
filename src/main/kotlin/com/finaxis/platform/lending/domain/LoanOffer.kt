package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.time.LocalDate

/** One charge of an offered loan. */
data class OfferedCharge(
    val code: String,
    val name: String,
    val timing: ChargeTiming,
    val role: ChargeRole,
    val amount: BigDecimal,
)

/** One instalment of an offered loan. */
data class OfferedInstalment(
    val number: Int,
    val dueOn: LocalDate,
    val principal: BigDecimal,
    val interest: BigDecimal,
    val charges: BigDecimal,
    val principalAfter: BigDecimal,
) {
    /** Everything due on the day. */
    val total: BigDecimal get() = principal + interest + charges
}

/** What an offered loan comes to. */
data class OfferedAmounts(
    /** What was approved, before any charge. */
    val approved: BigDecimal,
    val deducted: BigDecimal,
    val capitalised: BigDecimal,
    /** What the member gets. */
    val netPayout: BigDecimal,
    /** What the member owes from the first day. */
    val principal: BigDecimal,
    val totalInterest: BigDecimal,
    val totalPayable: BigDecimal,
    /** What the loan costs a year with interest and charges, in percent. */
    val effectiveRatePercent: BigDecimal,
)

/** The terms a member accepts beside the amounts. */
data class OfferedTerms(
    val interest: InterestTerms,
    val frequency: RepaymentFrequency,
    val allocationOrder: List<LoanComponent>,
    val prepaymentMode: PrepaymentMode,
    val security: List<SecurityRequirement>,
    val penalty: PenaltyRule?,
    /** What clearing the loan early costs. */
    val payoffCharges: List<LoanCharge>,
)

/**
 * The whole offer the applicant accepts or not (ADR 0069 N4), as if the loan were paid out on
 * [offeredOn]. It is stored as made and never changes.
 */
data class LoanOffer(
    val offeredOn: LocalDate,
    val currencyCode: String,
    val amounts: OfferedAmounts,
    val terms: OfferedTerms,
    val charges: List<OfferedCharge>,
    val schedule: List<OfferedInstalment>,
) {
    override fun toString(): String = "LoanOffer(offeredOn=$offeredOn)"

    /** How an offer is made. */
    companion object {
        /** The offer of [quote] under [terms]. */
        fun of(
            quote: LoanQuote,
            terms: LoanTerms,
            currencyCode: String,
        ): LoanOffer =
            LoanOffer(
                offeredOn = quote.request.paidOutOn,
                currencyCode = currencyCode,
                amounts =
                    OfferedAmounts(
                        approved = quote.request.amount,
                        deducted = quote.deducted,
                        capitalised = quote.capitalised,
                        netPayout = quote.received,
                        principal = quote.principal,
                        totalInterest = quote.totalInterest,
                        totalPayable = quote.totalPayable,
                        effectiveRatePercent = quote.effectiveRatePercent,
                    ),
                terms = termsOf(terms),
                charges =
                    quote.charges.map {
                        val (charge, amount) = it
                        OfferedCharge(charge.code, charge.name, charge.timing, charge.role, amount)
                    },
                schedule =
                    quote.lines.map {
                        OfferedInstalment(
                            number = it.number,
                            dueOn = it.period.dueOn,
                            principal = it.principalDue,
                            interest = it.interestDue,
                            charges = quote.feesOf(it),
                            principalAfter = it.principalAfter,
                        )
                    },
            )

        private fun termsOf(terms: LoanTerms) =
            OfferedTerms(
                interest = terms.interest,
                frequency = terms.repayment.frequency,
                allocationOrder = terms.repayment.allocationOrder,
                prepaymentMode = terms.repayment.prepaymentMode,
                security = terms.security,
                penalty = terms.penalty,
                payoffCharges = terms.charges.filter { it.timing == ChargeTiming.AT_PAYOFF },
            )
    }
}
