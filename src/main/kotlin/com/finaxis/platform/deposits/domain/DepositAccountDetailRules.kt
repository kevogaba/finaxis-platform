package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.time.LocalDate

private const val MAX_NAME_LENGTH = 100

/** What a `TARGET` account saves towards. */
data class DepositTarget(
    val amount: BigDecimal,
    val on: LocalDate,
) {
    override fun toString(): String = "DepositTarget(on=$on)"
}

/**
 * The first thing wrong with what is stated about a savings account of [type] on [today], or null.
 * A child's account names the child and a target account may name its target; no other does.
 */
internal fun savingsDetailsProblem(
    type: DepositProductType,
    details: DepositAccountDetails,
    currencyCode: String,
    today: LocalDate,
): String? {
    val child = details.beneficiary
    val target = details.target
    return firstProblem(
        (details.name == null || fitsName(details.name)) to
            "The name of the account is 1 to 100 characters.",
        ((child != null) == (type == DepositProductType.CHILDREN)) to
            "A children's account names the child, and no other account does.",
        (child == null || (fitsName(child.name) && !child.bornOn.isAfter(today))) to
            "The child's name is 1 to 100 characters and the date of birth is not in the future.",
        (target == null || type == DepositProductType.TARGET) to
            "Only a target savings account has a target.",
        (
            target == null ||
                (
                    target.amount.signum() > 0 &&
                        DepositAmounts.fits(target.amount, currencyCode)
                )
        ) to "The target amount must be positive and fit the currency.",
        (target == null || target.on.isAfter(today)) to
            "The target date must be after the business date.",
    )
}

private fun fitsName(name: String): Boolean =
    name.isNotBlank() && name.codePointCount(0, name.length) <= MAX_NAME_LENGTH
