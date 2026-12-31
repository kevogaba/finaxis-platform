package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import java.math.BigDecimal

/**
 * What a pack version says about loans (#606, ADR 0069): a grouped view of [PolicySnapshot],
 * reached by its `lending`. Each accessor refuses with `regulatory.parameter_missing` when the
 * version does not hold its key; no default is invented.
 */
class LendingPolicy internal constructor(
    private val values: Map<String, Any>,
) {
    /** Whether a committee has to approve every loan. */
    fun loanCommitteeRequired(): Boolean =
        values.required(RegulatoryParameterCatalog.LOAN_COMMITTEE_REQUIRED)

    /** The longest term of a loan, in months. */
    fun loanMaxTermMonths(): Long = values.required(RegulatoryParameterCatalog.LOAN_MAX_TERM_MONTHS)

    /** Whether paying a loan off early may cost a charge. */
    fun loanPrepaymentChargeAllowed(): Boolean =
        values.required(RegulatoryParameterCatalog.LOAN_PREPAYMENT_CHARGE_ALLOWED)

    /** How much of a loan has to be secured. */
    fun loanSecurityRule(): LoanSecurityRule =
        values.required(RegulatoryParameterCatalog.LOAN_SECURITY_RULE)

    /** Whether a loan product needs the regulator's approval. */
    fun loanProductNeedsAuthority(): Boolean =
        values.required(RegulatoryParameterCatalog.LOAN_PRODUCT_NEEDS_AUTHORITY)

    /** Whether the interest on a delinquent loan is capped at what was owed. */
    fun delinquentInterestCapped(): Boolean =
        values.required(RegulatoryParameterCatalog.DELINQUENT_INTEREST_CAPPED)

    /** The days in arrears after which a loan is delinquent. */
    fun loanDelinquentAfterDays(): Long =
        values.required(RegulatoryParameterCatalog.LOAN_DELINQUENT_AFTER_DAYS)

    /** What a loan application has to state. */
    fun loanApplicationRequiredFields(): Set<LoanApplicationField> =
        values.required(RegulatoryParameterCatalog.LOAN_APPLICATION_REQUIRED_FIELDS)

    /** The days within which a loan application has to be decided. */
    fun loanDecisionDays(): Long = values.required(RegulatoryParameterCatalog.LOAN_DECISION_DAYS)

    /** Whether a member who is behind with a loan gets no other. */
    fun loanRefusedWhileInDefault(): Boolean =
        values.required(RegulatoryParameterCatalog.LOAN_REFUSED_WHILE_IN_DEFAULT)

    /** The most one member owes when deposits cover the loan, in percent of core capital. */
    fun singleBorrowerSecuredPercent(): BigDecimal =
        values.required(RegulatoryParameterCatalog.SINGLE_BORROWER_SECURED_PERCENT)

    /** The most one member owes when they do not, in percent of core capital. */
    fun singleBorrowerOtherPercent(): BigDecimal =
        values.required(RegulatoryParameterCatalog.SINGLE_BORROWER_OTHER_PERCENT)
}

/** What the law may ask a loan application to state: `loan_application_required_fields`. */
enum class LoanApplicationField {
    /** What the money is for. */
    PURPOSE,

    /** The part of the economy the money goes to. */
    ECONOMIC_SECTOR,

    /** Whether the applicant is married. */
    MARITAL_STATUS,

    /** How many people live on their income. */
    DEPENDANTS,

    /** What they earn in a month. */
    INCOME,

    /** What is taken off their pay in a month. */
    DEDUCTIONS,

    /** What they spend in a month. */
    EXPENSES,

    /** What they own. */
    ASSETS,

    /** What they owe others. */
    OTHER_LOANS,
}

/** How much of a loan has to be secured by deposits, guarantors or collateral. */
enum class LoanSecurityRule {
    /** The law asks for no security. */
    NONE,

    /** A loan needs some security, of whatever worth. */
    PARTIAL,

    /** The security has to cover the whole loan. */
    FULL,
}
