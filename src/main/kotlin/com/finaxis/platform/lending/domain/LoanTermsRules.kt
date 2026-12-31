package com.finaxis.platform.lending.domain

import java.math.BigDecimal

/** Why terms are none a loan can have, and the [field] of the request it is about. */
data class TermsProblem(
    val detail: String,
    val field: String,
)

/**
 * What the terms of every loan product have to be, whoever approves them and in whatever market
 * (ADR 0069 N1). What the law, the by-laws and the accounts ask is checked by the service.
 */
object LoanTermsRules {
    private const val MAXIMUM_DAYS = 365
    private val MAXIMUM_RATE = BigDecimal(200)

    /** The first thing wrong with [terms] in amounts of [currencyCode], or null. */
    fun problemWith(
        terms: LoanTerms,
        currencyCode: String,
    ): TermsProblem? =
        sequenceOf(
            { problemOfAmounts(terms, currencyCode) },
            { problemOfInterest(terms.interest) },
            { RepaymentTermsRules.problemWith(terms) },
            { AppraisalTermsRules.problemWith(terms, currencyCode) },
            { ChargeTermsRules.problemWith(terms, currencyCode) },
            { problemOfOffer(terms) },
        ).firstNotNullOfOrNull { it() }

    private fun problemOfAmounts(
        terms: LoanTerms,
        currencyCode: String,
    ): TermsProblem? {
        val step = terms.repayment.roundingStep
        return unless(
            isAmount(terms.amountMin, currencyCode),
            "amount_min",
            "The smallest loan is an amount of the currency above zero.",
        ) ?: unless(
            isAmount(terms.amountMax, currencyCode) && terms.amountMax >= terms.amountMin,
            "amount_max",
            "The largest loan is an amount of the currency and not below the smallest.",
        ) ?: unless(
            isAmount(step, currencyCode) && step <= terms.amountMin,
            "repayment.rounding_step",
            "The rounding step is an amount of the currency and not above the smallest loan.",
        )
    }

    private fun problemOfInterest(interest: InterestTerms): TermsProblem? =
        unless(
            interest.annualRate.signum() >= 0 &&
                interest.annualRate <= MAXIMUM_RATE &&
                hasPercentScale(interest.annualRate),
            "interest.annual_rate",
            "The rate is a percent a year from 0 to 200, with 6 decimals at most.",
        ) ?: unless(
            interest.method != InterestMethod.FLAT || interest.late == LateInterest.AS_SCHEDULED,
            "interest.late_interest",
            "Flat interest is always as scheduled.",
        )

    private fun problemOfOffer(terms: LoanTerms): TermsProblem? {
        val methods = terms.offer.acceptanceMethods
        val reference = terms.authorityApprovalReference
        return unless(
            methods.isNotEmpty() && methods.toSet().size == methods.size,
            "offer.acceptance_methods",
            "There is at least one way to accept an offer, and none twice.",
        ) ?: unless(
            terms.offer.days in 1..MAXIMUM_DAYS,
            "offer.days",
            "An offer stands for 1 to 365 days.",
        ) ?: unless(
            reference == null || isName(reference),
            "authority_approval_reference",
            "The reference is 1 to 200 characters.",
        )
    }
}
