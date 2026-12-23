package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog

/**
 * What a pack version says about member shares (#553, ADR 0064 S3): a grouped view of
 * [PolicySnapshot], reached by its `shares`. Each accessor refuses with
 * `regulatory.parameter_missing` when the version does not hold its key; no default is invented.
 */
class ShareTermsPolicy internal constructor(
    private val values: Map<String, Any>,
) {
    /** Whether a member's shares may be refunded. */
    fun shareRefundAllowed(): Boolean =
        values.requiredValue(RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED)

    /** Whether compulsory shares may be set off against a member's debt. */
    fun compulsorySharesSeizable(): Boolean =
        values.requiredValue(RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE)

    /** Whether raising the par value or the minimum needs the regulator's approval. */
    fun shareTermsIncreaseRequiresApproval(): Boolean =
        values.requiredValue(RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL)
}
