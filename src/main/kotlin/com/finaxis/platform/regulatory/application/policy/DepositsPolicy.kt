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
}
