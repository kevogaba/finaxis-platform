package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import java.math.BigDecimal

/**
 * What a pack version says about deposits and savings (#587, ADR 0068 N1): a grouped view of
 * [PolicySnapshot], reached by its `deposits`. Each accessor refuses with
 * `regulatory.parameter_missing` when the version does not hold its key; no default is invented.
 */
class DepositsPolicy internal constructor(
    private val values: Map<String, Any>,
) {
    /** The names of the deposit product types a society of the pack may offer. */
    fun depositProductTypesAllowed(): List<String> =
        values.required(RegulatoryParameterCatalog.DEPOSIT_PRODUCT_TYPES_ALLOWED)

    /** Whether a member's savings may move to another member's account. */
    fun memberToMemberTransferAllowed(): Boolean =
        values.required(RegulatoryParameterCatalog.MEMBER_TO_MEMBER_TRANSFER_ALLOWED)

    /** The percentage of interest on deposits withheld as tax. */
    fun interestWithholdingTaxPercent(): BigDecimal =
        values.required(RegulatoryParameterCatalog.INTEREST_WITHHOLDING_TAX_PERCENT)

    /** The most months without the member's activity before savings are dormant. */
    fun savingsDormancyMonths(): Long =
        values.required(RegulatoryParameterCatalog.SAVINGS_DORMANCY_MONTHS)

    /** The months without the member's activity after which savings are unclaimed. */
    fun unclaimedAfterMonths(): Long =
        values.required(RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS)

    /** The same for a fixed deposit that renewed itself. */
    fun unclaimedAfterMonthsRenewingTerm(): Long =
        values.required(RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS_RENEWING_TERM)

    /** Where unclaimed savings go: `AUTHORITY` or `SOCIETY_RESERVE`. */
    fun unclaimedDestination(): String =
        values.required(RegulatoryParameterCatalog.UNCLAIMED_DESTINATION)

    /** The days of notice before they go there. */
    fun unclaimedNoticeDays(): Long =
        values.required(RegulatoryParameterCatalog.UNCLAIMED_NOTICE_DAYS)

    /** Whether the general meeting has to agree first. */
    fun unclaimedNeedsGeneralMeeting(): Boolean =
        values.required(RegulatoryParameterCatalog.UNCLAIMED_NEEDS_GENERAL_MEETING)

    /** The days within which a member who leaves is refunded. */
    fun depositRefundMaxDays(): Long =
        values.required(RegulatoryParameterCatalog.DEPOSIT_REFUND_MAX_DAYS)

    /** The days of notice before deposits pay the member's loan. */
    fun depositOffsetNoticeDays(): Long =
        values.required(RegulatoryParameterCatalog.DEPOSIT_OFFSET_NOTICE_DAYS)
}
