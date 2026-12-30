package com.finaxis.platform.lending.domain

/** What the penalty and the charges of every loan product have to be (ADR 0069 N8). */
internal object ChargeTermsRules {
    private const val MAXIMUM_CHARGES = 20
    private const val MAXIMUM_DAYS = 365
    private val CODE = Regex("^[A-Z][A-Z0-9_]{0,19}$")

    /** The first thing wrong with the penalty or a charge of [terms], or null. */
    fun problemWith(
        terms: LoanTerms,
        currencyCode: String,
    ): TermsProblem? =
        terms.penalty?.let { problemOfPenalty(it, currencyCode) }
            ?: problemOfCharges(terms.charges, currencyCode)

    private fun problemOfPenalty(
        penalty: PenaltyRule,
        currencyCode: String,
    ): TermsProblem? =
        unless(
            isValue(penalty.basis, penalty.value, currencyCode),
            "penalty.value",
            "A penalty is an amount above zero, or a percent up to 100.",
        ) ?: unless(
            (penalty.base != null) == (penalty.basis == ChargeBasis.PERCENT),
            "penalty.base",
            "A penalty in percent, and no other, says what it is a part of.",
        ) ?: unless(
            penalty.graceDays in 0..MAXIMUM_DAYS,
            "penalty.grace_days",
            "The days without a penalty are 0 to 365.",
        ) ?: unless(
            penalty.maximum == null || isAmount(penalty.maximum, currencyCode),
            "penalty.maximum",
            "The most a penalty comes to is an amount above zero.",
        )

    private fun problemOfCharges(
        charges: List<LoanCharge>,
        currencyCode: String,
    ): TermsProblem? =
        unless(
            charges.size <= MAXIMUM_CHARGES && charges.distinctBy { it.code }.size == charges.size,
            "charges",
            "A product has at most 20 charges, each with a code of its own.",
        ) ?: charges.withIndex().firstNotNullOfOrNull { (index, charge) ->
            problemOf(charge, currencyCode)?.let { TermsProblem(it, "charges[$index]") }
        }

    private fun problemOf(
        charge: LoanCharge,
        currencyCode: String,
    ): String? =
        when {
            !CODE.matches(charge.code) || !isName(charge.name) -> {
                "A charge has a code of up to 20 capital letters, digits and underscores, and a " +
                    "name of up to 200 characters."
            }

            !isValue(charge.basis, charge.value, currencyCode) -> {
                "A charge is an amount above zero, or a percent up to 100."
            }

            !hasBounds(charge, currencyCode) -> {
                "Only a percent has a least and a most amount, the least not above the most."
            }

            charge.role == ChargeRole.INSURANCE_PAYABLE &&
                charge.timing == ChargeTiming.AT_PAYOFF -> {
                "No premium is due for clearing a loan early."
            }

            else -> {
                null
            }
        }

    private fun hasBounds(
        charge: LoanCharge,
        currencyCode: String,
    ): Boolean {
        val bounds = listOfNotNull(charge.minimum, charge.maximum)
        return (bounds.isEmpty() || charge.basis == ChargeBasis.PERCENT) &&
            bounds.all { isAmount(it, currencyCode) } &&
            bounds == bounds.sorted()
    }
}
