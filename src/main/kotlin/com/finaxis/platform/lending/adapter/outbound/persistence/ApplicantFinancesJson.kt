package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.MaritalStatus
import com.finaxis.platform.lending.domain.OtherLoan
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

private val mapper: JsonMapper = JsonMapper.builder().build()

/**
 * What the applicant said of their finances, as the text that is encrypted. It writes and reads
 * the tree itself, as [LoanTermsJson] does; every amount is text, and what was not stated is left
 * out.
 */
internal object ApplicantFinancesJson {
    private const val MARITAL_STATUS = "marital_status"
    private const val DEPENDANTS = "dependants"
    private const val INCOME = "monthly_income"
    private const val DEDUCTIONS = "monthly_deductions"
    private const val EXPENSES = "monthly_expenses"
    private const val ASSETS = "assets_value"
    private const val OTHER_LOANS = "other_loans"
    private const val LENDER = "lender"
    private const val OUTSTANDING = "outstanding"
    private const val INSTALMENT = "monthly_instalment"

    /** The text to encrypt. */
    fun encode(finances: ApplicantFinances): String {
        val node = mapper.createObjectNode()
        finances.maritalStatus?.let { node.put(MARITAL_STATUS, it.name) }
        finances.dependants?.let { node.put(DEPENDANTS, it) }
        node.putAmount(INCOME, finances.monthlyIncome)
        node.putAmount(DEDUCTIONS, finances.monthlyDeductions)
        node.putAmount(EXPENSES, finances.monthlyExpenses)
        node.putAmount(ASSETS, finances.assetsValue)
        finances.otherLoans?.let { loans ->
            val array = node.putArray(OTHER_LOANS)
            loans.forEach {
                array
                    .addObject()
                    .put(LENDER, it.lender)
                    .put(OUTSTANDING, it.outstanding.toPlainString())
                    .put(INSTALMENT, it.monthlyInstalment.toPlainString())
            }
        }
        return mapper.writeValueAsString(node)
    }

    /** What the decrypted [text] says. */
    fun decode(text: String): ApplicantFinances {
        val node = mapper.readTree(text)
        return ApplicantFinances(
            maritalStatus = node.get(MARITAL_STATUS)?.stringValue()?.let(MaritalStatus::valueOf),
            dependants = node.get(DEPENDANTS)?.intValue(),
            monthlyIncome = node.amount(INCOME),
            monthlyDeductions = node.amount(DEDUCTIONS),
            monthlyExpenses = node.amount(EXPENSES),
            assetsValue = node.amount(ASSETS),
            otherLoans =
                node.get(OTHER_LOANS)?.values()?.map {
                    OtherLoan(
                        lender = checkNotNull(it.get(LENDER)).stringValue(),
                        outstanding = checkNotNull(it.amount(OUTSTANDING)),
                        monthlyInstalment = checkNotNull(it.amount(INSTALMENT)),
                    )
                },
        )
    }

    private fun ObjectNode.putAmount(
        name: String,
        amount: BigDecimal?,
    ) {
        amount?.let { put(name, it.toPlainString()) }
    }

    private fun JsonNode.amount(name: String): BigDecimal? =
        get(name)?.stringValue()?.toBigDecimal()
}
