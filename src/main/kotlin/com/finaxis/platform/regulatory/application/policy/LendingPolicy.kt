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
}
