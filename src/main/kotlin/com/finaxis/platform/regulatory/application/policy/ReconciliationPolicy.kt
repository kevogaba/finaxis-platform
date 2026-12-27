package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog

/**
 * How long money that does not match may wait, in business days (#577, ADR 0067 M8): a grouped view
 * of [PolicySnapshot], reached by its `reconciliation`. Each accessor refuses with
 * `regulatory.parameter_missing` when the version in force omits its key; a consumer then sets no
 * date.
 */
class ReconciliationPolicy internal constructor(
    private val values: Map<String, Any>,
) {
    /** The business days to explain it. */
    fun reconciliationResolveDays(): Long =
        values.required(RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS)

    /** The business days after which it is escalated: [reconciliationResolveDays] or more. */
    fun reconciliationEscalateDays(): Long =
        values.required(RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS)
}
