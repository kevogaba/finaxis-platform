package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog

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
