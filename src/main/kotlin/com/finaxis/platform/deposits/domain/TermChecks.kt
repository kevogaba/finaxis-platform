package com.finaxis.platform.deposits.domain

import java.math.BigDecimal

private val PERCENT = BigDecimal(100)

/** The detail of the first of [checks] that does not hold, or null. */
internal fun firstProblem(vararg checks: Pair<Boolean, String>): String? =
    checks.firstOrNull { (holds, _) -> !holds }?.second

/** Whether every amount of [terms] fits [currencyCode], and what to say when one does not. */
internal fun amountsFit(
    terms: DepositTerms,
    currencyCode: String,
): Pair<Boolean, String> {
    val amounts =
        terms.rateTiers.map { it.from } +
            terms.charges?.stated().orEmpty() +
            terms.minimumInterestBalance +
            terms.minimumBalance
    return amounts.all { DepositAmounts.fits(it, currencyCode) } to
        "An amount is not negative and fits the currency."
}

/** Whether [value] is 0 to 100 with at most [scale] decimals. */
internal fun isPercent(
    value: BigDecimal,
    scale: Int,
): Boolean = value.signum() >= 0 && value <= PERCENT && value.stripTrailingZeros().scale() <= scale

/** Whether nothing is said about withdrawing, charging or an account left alone. */
internal fun DepositTerms.hasNoAccessRules(): Boolean =
    listOf(withdrawalLimitCount, withdrawalsFrom, withdrawalsTo, charges, dormancyMonths)
        .all { it == null }

/** Whether no length of a fixed term is stated. */
internal fun DepositTerms.hasNoMonths(): Boolean = termMonthsMin == null && termMonthsMax == null

/** Whether nothing is said about a term. */
internal fun DepositTerms.hasNoTerm(): Boolean =
    hasNoMonths() && callNoticeDays == null && earlyInterestPercent == null
