package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.application.catalog.CitationForm.DECISION
import com.finaxis.platform.regulatory.application.catalog.CitationForm.INSTRUMENT
import com.finaxis.platform.regulatory.application.policy.LoanApplicationField
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal

/** What the law says of loans (#605, ADR 0069 N1), the last keys of the v1 catalogue. */
internal object LoanParameterEntries {
    private const val EPIC = "E6"

    // Sanity bounds, not regulatory figures.
    private val MAXIMUM_LOAN_MONTHS = BigDecimal("480")
    private val MAXIMUM_NOTICE_DAYS = BigDecimal("365")
    private val MAXIMUM_PERCENT = BigDecimal("100")

    private val loanCommitteeRequired =
        rule(
            key = RegulatoryParameterCatalog.LOAN_COMMITTEE_REQUIRED,
            description = "Whether a committee has to approve every loan.",
        )

    private val loanMaxTermMonths =
        period(
            key = RegulatoryParameterCatalog.LOAN_MAX_TERM_MONTHS,
            unit = "months",
            description = "The longest term of a loan, in months.",
            maximum = MAXIMUM_LOAN_MONTHS,
        )

    private val loanPrepaymentChargeAllowed =
        rule(
            key = RegulatoryParameterCatalog.LOAN_PREPAYMENT_CHARGE_ALLOWED,
            description = "Whether paying a loan off early may cost a charge.",
        )

    private val loanSecurityRule =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.LOAN_SECURITY_RULE,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "",
            owningEpic = EPIC,
            description = "How much of a loan has to be secured.",
            citationForms = setOf(INSTRUMENT, DECISION),
            allowedValues = listOf("NONE", "PARTIAL", "FULL"),
        )

    private val loanProductNeedsAuthority =
        rule(
            key = RegulatoryParameterCatalog.LOAN_PRODUCT_NEEDS_AUTHORITY,
            description = "Whether a loan product needs the regulator's approval.",
        )

    private val delinquentInterestCapped =
        rule(
            key = RegulatoryParameterCatalog.DELINQUENT_INTEREST_CAPPED,
            description = "Whether the interest on a delinquent loan is capped at what was owed.",
        )

    private val loanDelinquentAfterDays =
        period(
            key = RegulatoryParameterCatalog.LOAN_DELINQUENT_AFTER_DAYS,
            unit = "days",
            description = "The days in arrears after which a loan is delinquent.",
            maximum = MAXIMUM_NOTICE_DAYS,
        )

    private val loanApplicationRequiredFields =
        RegulatoryParameterDefinition(
            key = RegulatoryParameterCatalog.LOAN_APPLICATION_REQUIRED_FIELDS,
            valueType = RegulatoryParameterValueType.ENUM,
            unit = "",
            owningEpic = EPIC,
            description = "What a loan application has to state.",
            citationForms = setOf(INSTRUMENT, DECISION),
            list = true,
            maximumItems = LoanApplicationField.entries.size,
            allowedValues = LoanApplicationField.entries.map { it.name },
        )

    private val loanDecisionDays =
        period(
            key = RegulatoryParameterCatalog.LOAN_DECISION_DAYS,
            unit = "days",
            description = "The days within which a loan application has to be decided.",
            maximum = MAXIMUM_NOTICE_DAYS,
        )

    private val loanRefusedWhileInDefault =
        rule(
            key = RegulatoryParameterCatalog.LOAN_REFUSED_WHILE_IN_DEFAULT,
            description = "Whether a member who is behind with a loan gets no other.",
        )

    private val singleBorrowerSecured =
        shareOfCapital(
            key = RegulatoryParameterCatalog.SINGLE_BORROWER_SECURED_PERCENT,
            description =
                "The most the loans of one member are, in percent of core capital, when the " +
                    "loan is covered by deposits.",
        )

    private val singleBorrowerOther =
        shareOfCapital(
            key = RegulatoryParameterCatalog.SINGLE_BORROWER_OTHER_PERCENT,
            description =
                "The most the loans of one member are, in percent of core capital, when the " +
                    "loan is not covered by deposits.",
        )

    /** Every definition, in the ERD's order. */
    val all: List<RegulatoryParameterDefinition> =
        listOf(
            loanCommitteeRequired,
            loanMaxTermMonths,
            loanPrepaymentChargeAllowed,
            loanSecurityRule,
            loanProductNeedsAuthority,
            delinquentInterestCapped,
            loanDelinquentAfterDays,
            loanApplicationRequiredFields,
            loanDecisionDays,
            loanRefusedWhileInDefault,
            singleBorrowerSecured,
            singleBorrowerOther,
        )

    /** A whole number of months or days, from 1 to [maximum]. */
    private fun period(
        key: String,
        unit: String,
        description: String,
        maximum: BigDecimal,
    ) = RegulatoryParameterDefinition(
        key = key,
        valueType = RegulatoryParameterValueType.INTEGER,
        unit = unit,
        owningEpic = EPIC,
        description = description,
        citationForms = setOf(INSTRUMENT, DECISION),
        minimum = BigDecimal.ONE,
        maximum = maximum,
    )

    /** A share of the society's core capital, in percent: a prudential value, so from the law. */
    private fun shareOfCapital(
        key: String,
        description: String,
    ) = RegulatoryParameterDefinition(
        key = key,
        valueType = RegulatoryParameterValueType.PERCENT,
        unit = "%",
        owningEpic = EPIC,
        description = description,
        citationForms = setOf(INSTRUMENT),
        maximum = MAXIMUM_PERCENT,
    )

    /** A rule that is on or off. */
    private fun rule(
        key: String,
        description: String,
    ) = RegulatoryParameterDefinition(
        key = key,
        valueType = RegulatoryParameterValueType.BOOLEAN,
        unit = "",
        owningEpic = EPIC,
        description = description,
        citationForms = setOf(INSTRUMENT, DECISION),
    )
}
