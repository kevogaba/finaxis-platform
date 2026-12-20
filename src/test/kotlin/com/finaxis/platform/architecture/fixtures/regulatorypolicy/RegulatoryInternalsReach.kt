package com.finaxis.platform.architecture.fixtures.regulatorypolicy

import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import java.time.LocalDate

/**
 * A planted violation of `RegulatoryPolicyBoundaryRuleTests`: a class outside `regulatory` that
 * reaches into the module's internals (the pack-version digest) instead of the policy interface.
 * The rule must name this class.
 */
internal object RegulatoryInternalsReach {
    /** The digest of a planted version, read straight from the module's internals. */
    fun digest(): String =
        PackVersionDigest.of(
            "XJ-R510J0-TIER3A",
            1,
            LocalDate.of(2050, 1, 1),
            emptyList(),
        )
}
