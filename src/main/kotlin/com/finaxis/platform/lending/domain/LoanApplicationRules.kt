package com.finaxis.platform.lending.domain

import java.math.BigDecimal

/** What an application may say, whatever the product and the law ask of it. Pure. */
object LoanApplicationRules {
    private const val MAX_PURPOSE = 500
    private const val MAX_LENDER = 200
    private const val MAX_DEPENDANTS = 99
    private const val MAX_OTHER_LOANS = 50
    private const val MAX_INSTALMENTS = 3650
    private val SECTOR = Regex("^[A-Z][A-Z0-9_]{0,59}$")

    /** What is wrong with [request] on its own, or null. */
    fun problemWith(
        request: LoanRequest,
        currencyCode: String,
    ): TermsProblem? =
        unless(
            isAmount(request.amount, currencyCode),
            "amount",
            "The amount must be above zero and fit the currency.",
        ) ?: unless(
            request.instalments in 1..MAX_INSTALMENTS,
            "instalments",
            "The number of instalments is out of range.",
        ) ?: unless(
            request.purpose == null || isText(request.purpose, MAX_PURPOSE),
            "purpose",
            "The purpose is 1 to 500 characters.",
        ) ?: unless(
            request.economicSector == null || SECTOR.matches(request.economicSector),
            "economic_sector",
            "The sector is a code of capital letters, digits and underscores.",
        )

    /** What is wrong with [finances] on their own, or null. */
    fun problemWith(
        finances: ApplicantFinances,
        currencyCode: String,
    ): TermsProblem? =
        unless(
            finances.dependants == null || finances.dependants in 0..MAX_DEPENDANTS,
            "finances.dependants",
            "The number of dependants is out of range.",
        ) ?: amounts(finances).firstNotNullOfOrNull { (field, amount) ->
            unless(
                amount == null || LoanAmounts.fits(amount, currencyCode),
                field,
                "The amount must not be negative and must fit the currency.",
            )
        } ?: problemWithLoans(finances.otherLoans.orEmpty(), currencyCode)

    private fun amounts(finances: ApplicantFinances): List<Pair<String, BigDecimal?>> =
        listOf(
            "finances.monthly_income" to finances.monthlyIncome,
            "finances.monthly_deductions" to finances.monthlyDeductions,
            "finances.monthly_expenses" to finances.monthlyExpenses,
            "finances.assets_value" to finances.assetsValue,
        )

    private fun problemWithLoans(
        loans: List<OtherLoan>,
        currencyCode: String,
    ): TermsProblem? =
        unless(
            loans.size <= MAX_OTHER_LOANS,
            "finances.other_loans",
            "At most 50 other loans are stated.",
        ) ?: loans.withIndex().firstNotNullOfOrNull { (index, loan) ->
            unless(
                isText(loan.lender, MAX_LENDER) &&
                    LoanAmounts.fits(loan.outstanding, currencyCode) &&
                    LoanAmounts.fits(loan.monthlyInstalment, currencyCode),
                "finances.other_loans[$index]",
                "Another loan needs a lender and two amounts that fit the currency.",
            )
        }

    private fun isText(
        text: String,
        maximum: Int,
    ): Boolean = text.isNotBlank() && text.codePointCount(0, text.length) <= maximum
}
