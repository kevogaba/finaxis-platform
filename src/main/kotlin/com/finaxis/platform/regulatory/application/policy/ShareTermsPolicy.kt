package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import java.math.BigDecimal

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
        values.required(RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED)

    /** Whether compulsory shares may be set off against a member's debt. */
    fun compulsorySharesSeizable(): Boolean =
        values.required(RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE)

    /** Whether raising the par value or the minimum needs the regulator's approval. */
    fun shareTermsIncreaseRequiresApproval(): Boolean =
        values.required(RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL)

    /** The most of the share capital one member may hold, a percentage from 0 to 100. */
    fun maxShareOwnershipPercent(): BigDecimal =
        values.required(RegulatoryParameterCatalog.MAX_SHARE_OWNERSHIP_PERCENT)

    /** Whether a member may transfer shares to another (S20). */
    fun shareTransferAllowed(): Boolean =
        values.required(RegulatoryParameterCatalog.SHARE_TRANSFER_ALLOWED)

    /** The months shares are held before they are transferred; zero asks for none (S20). */
    fun shareTransferMinHoldingMonths(): Long =
        values.required(RegulatoryParameterCatalog.SHARE_TRANSFER_MIN_HOLDING_MONTHS)

    /** The days of notice before shares pay a loan; zero asks for none (S5). */
    fun shareOffsetNoticeDays(): Long =
        values.required(RegulatoryParameterCatalog.SHARE_OFFSET_NOTICE_DAYS)

    /** The names of the bases a dividend may be worked out on (S6). */
    fun dividendAllowedBases(): List<String> =
        values.required(RegulatoryParameterCatalog.DIVIDEND_ALLOWED_BASES)

    /** The part of the minimum share capital due at admission, a percentage from 0 to 100 (S8). */
    fun shareBuildupInitialPercent(): BigDecimal =
        values.required(RegulatoryParameterCatalog.SHARE_BUILDUP_INITIAL_PERCENT)

    /** Whether the regulator approves a dividend first (S6). */
    fun dividendRequiresRegulatorApproval(): Boolean =
        values.required(RegulatoryParameterCatalog.DIVIDEND_REQUIRES_REGULATOR_APPROVAL)

    /** The tax withheld from a dividend, a percentage from 0 to 100 (S21). */
    fun dividendWithholdingTaxPercent(): BigDecimal =
        values.required(RegulatoryParameterCatalog.DIVIDEND_WITHHOLDING_TAX_PERCENT)
}
