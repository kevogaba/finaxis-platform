package com.finaxis.platform.lending.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an application may say, whatever the product and the law ask of it (#608). */
class LoanApplicationRulesTests {
    @Test
    fun `a request names the field that cannot be right`() {
        assertNull(LoanApplicationRules.problemWith(REQUEST, "KES"))
        mapOf(
            "amount" to REQUEST.copy(amount = BigDecimal("0.005")),
            "instalments" to REQUEST.copy(instalments = 0),
            "purpose" to REQUEST.copy(purpose = "x".repeat(501)),
            "economic_sector" to REQUEST.copy(economicSector = "1A"),
        ).forEach { (field, request) ->
            assertEquals(field, LoanApplicationRules.problemWith(request, "KES")?.field)
        }
        assertNull(LoanApplicationRules.problemWith(REQUEST.copy(purpose = null), "KES"))
    }

    @Test
    fun `finances may leave parts out, but what they state has to fit`() {
        assertNull(LoanApplicationRules.problemWith(ApplicantFinances(), "KES"))
        val loan = OtherLoan("Bank", BigDecimal.TEN, BigDecimal.ONE)
        mapOf(
            "finances.dependants" to ApplicantFinances(dependants = 100),
            "finances.monthly_income" to ApplicantFinances(monthlyIncome = BigDecimal("-1")),
            "finances.assets_value" to ApplicantFinances(assetsValue = BigDecimal("0.001")),
            "finances.other_loans" to ApplicantFinances(otherLoans = List(51) { loan }),
            "finances.other_loans[1]" to
                ApplicantFinances(otherLoans = listOf(loan, loan.copy(lender = ""))),
        ).forEach { (field, finances) ->
            assertEquals(field, LoanApplicationRules.problemWith(finances, "KES")?.field)
        }
    }

    @Test
    fun `every field the law may ask for is unstated in an empty application and never printed`() {
        val nothing = REQUEST.copy(purpose = null)
        RequiredApplicationField.entries.forEach {
            assertFalse(it.isStatedIn(nothing, ApplicantFinances()), it.name)
        }
        assertTrue(
            RequiredApplicationField.OTHER_LOANS.isStatedIn(
                nothing,
                ApplicantFinances(otherLoans = emptyList()),
            ),
        )
        assertFalse("${REQUEST.copy(purpose = "Secret")}".contains("Secret"))
    }

    private companion object {
        val REQUEST =
            LoanRequest(
                amount = BigDecimal("5000"),
                instalments = 12,
                purpose = "A cow",
                economicSector = null,
                insiderDeclared = null,
                creditConsent = null,
            )
    }
}
