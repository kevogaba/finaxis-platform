package com.finaxis.platform.lending.domain

/** What the instalments of every loan product have to be (ADR 0069 N6). */
internal object RepaymentTermsRules {
    private const val MAXIMUM_INSTALMENTS = 520
    private const val MAXIMUM_FIRST_DAYS = 92
    private const val MAXIMUM_DUE_DAY = 31

    /** The first thing wrong with the instalments of [terms], or null. */
    fun problemWith(terms: LoanTerms): TermsProblem? =
        problemOfInstalments(terms.repayment)
            ?: problemOfGrace(terms)
            ?: problemOfDueDates(terms.repayment)

    private fun problemOfInstalments(repayment: RepaymentTerms): TermsProblem? =
        unless(
            repayment.instalmentsMin in 1..repayment.instalmentsMax,
            "repayment.instalments_min",
            "The fewest instalments are at least 1 and not above the most.",
        ) ?: unless(
            repayment.instalmentsMax <= MAXIMUM_INSTALMENTS,
            "repayment.instalments_max",
            "A loan has at most 520 instalments.",
        ) ?: unless(
            repayment.allocationOrder.size == LoanComponent.entries.size &&
                repayment.allocationOrder.toSet() == LoanComponent.entries.toSet(),
            "repayment.allocation_order",
            "The order names penalty, fee, interest and principal, each once.",
        )

    private fun problemOfGrace(terms: LoanTerms): TermsProblem? {
        val repayment = terms.repayment
        return unless(
            repayment.principalGrace in 0 until repayment.instalmentsMin,
            "repayment.principal_grace",
            "Fewer instalments than the shortest loan has may be without principal.",
        ) ?: unless(
            repayment.interestGrace in 0..repayment.principalGrace,
            "repayment.interest_grace",
            "An instalment without interest is also one without principal.",
        ) ?: unless(
            terms.interest.method != InterestMethod.BULLET || repayment.principalGrace == 0,
            "repayment.principal_grace",
            "A bullet loan pays its principal with the last instalment and has no grace.",
        )
    }

    private fun problemOfDueDates(repayment: RepaymentTerms): TermsProblem? {
        val day = repayment.dueDay
        return unless(
            day == null || (repayment.frequency.months != null && day in 1..MAXIMUM_DUE_DAY),
            "repayment.due_day",
            "The due day is one of the month, for monthly and quarterly instalments only.",
        ) ?: unless(
            repayment.firstInstalmentDays in 0..MAXIMUM_FIRST_DAYS,
            "repayment.first_instalment_days",
            "The first instalment waits from 0 to 92 days.",
        )
    }
}
