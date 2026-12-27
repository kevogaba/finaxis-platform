package com.finaxis.platform.deposits.domain

private const val MAX_TIERS = 20
private const val MAX_MONTHS = 120
private const val MAX_NOTICE_DAYS = 365
private const val MONTHS_IN_YEAR = 12
private const val RATE_SCALE = 6
private const val PERCENT_SCALE = 2

/** The types whose money is held for a term. */
internal val TERM_TYPES = setOf(DepositProductType.FIXED, DepositProductType.CALL)

/** The first thing wrong with [terms] for a savings product of [type], or null. */
internal fun savingsTermsProblem(
    type: DepositProductType,
    terms: DepositTerms,
    currencyCode: String,
): String? =
    firstProblem(
        amountsFit(terms, currencyCode),
        tiersMatchPayment(terms) to
            "A product that pays interest states a rate table of 1 to $MAX_TIERS tiers, and " +
            "how it applies; one that pays none states neither.",
        tiersAreOrdered(terms.rateTiers) to
            "The first tier starts from 0 and each next one from a higher balance, and a " +
            "rate is 0 to 100 percent.",
    ) ?: if (type in TERM_TYPES) problemWithTerm(type, terms) else problemOnDemand(type, terms)

private fun problemWithTerm(
    type: DepositProductType,
    terms: DepositTerms,
): String? {
    val fixed = type == DepositProductType.FIXED
    return firstProblem(
        (terms.interestPayment == InterestPayment.AT_MATURITY) to
            "A term deposit pays its interest when the term ends.",
        (terms.minimumBalance.signum() == 0 && terms.hasNoAccessRules()) to
            "A term deposit has no withdrawal, charge or dormancy rules.",
        (if (fixed) monthsInOrder(terms) else terms.hasNoMonths()) to
            "A fixed deposit, and only one, states its shortest and longest term, of 1 to " +
            "$MAX_MONTHS months.",
        ((terms.callNoticeDays != null) != fixed && noticeFits(terms)) to
            "A call deposit, and only one, states its notice, of 1 to $MAX_NOTICE_DAYS days.",
        percentFits(terms) to
            "A term deposit states what part of its interest is kept when it ends early, " +
            "from 0 to 100 percent.",
    )
}

private fun problemOnDemand(
    type: DepositProductType,
    terms: DepositTerms,
): String? =
    firstProblem(
        terms.hasNoTerm() to "Only a fixed or call deposit states term rules.",
        (terms.interestPayment != InterestPayment.AT_MATURITY) to
            "Only a fixed or call deposit pays its interest when the term ends.",
        (terms.dormancyMonths in 1..MAX_MONTHS) to
            "A savings product states after how many months without activity an account is " +
            "dormant, from 1 to $MAX_MONTHS.",
        (terms.withdrawalLimitCount == null || terms.withdrawalLimitCount > 0) to
            "A limit on withdrawals is at least 1 a month.",
        withdrawalMonthsFit(type, terms) to
            "A holiday product, and only one, may state the months withdrawals are open, " +
            "from 1 to $MONTHS_IN_YEAR, both or neither.",
        (terms.charges == null || terms.charges.stated().any { it.signum() > 0 }) to
            "The charges state at least one amount above zero, or are left out.",
    )

private fun tiersMatchPayment(terms: DepositTerms): Boolean =
    if (terms.interestPayment == InterestPayment.NONE) {
        terms.rateTiers.isEmpty() && terms.tierMethod == null
    } else {
        terms.rateTiers.size in 1..MAX_TIERS && terms.tierMethod != null
    }

private fun tiersAreOrdered(tiers: List<RateTier>): Boolean =
    (tiers.isEmpty() || tiers.first().from.signum() == 0) &&
        tiers.zipWithNext().all { (lower, higher) -> lower.from < higher.from } &&
        tiers.all { isPercent(it.rate, RATE_SCALE) }

private fun monthsInOrder(terms: DepositTerms): Boolean {
    val shortest = terms.termMonthsMin ?: 0
    val longest = terms.termMonthsMax ?: 0
    return shortest >= 1 && longest in shortest..MAX_MONTHS
}

private fun noticeFits(terms: DepositTerms): Boolean =
    terms.callNoticeDays == null || terms.callNoticeDays in 1..MAX_NOTICE_DAYS

private fun percentFits(terms: DepositTerms): Boolean =
    terms.earlyInterestPercent != null && isPercent(terms.earlyInterestPercent, PERCENT_SCALE)

private fun withdrawalMonthsFit(
    type: DepositProductType,
    terms: DepositTerms,
): Boolean {
    val months = listOfNotNull(terms.withdrawalsFrom, terms.withdrawalsTo)
    if (months.isEmpty()) return true
    return type == DepositProductType.HOLIDAY &&
        months.size == 2 &&
        months.all { it in 1..MONTHS_IN_YEAR }
}
