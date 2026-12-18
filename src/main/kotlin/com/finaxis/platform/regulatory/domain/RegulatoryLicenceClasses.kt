package com.finaxis.platform.regulatory.domain

/**
 * The licence classes of ADR 0060 D2 as amended by Q10: two Tanzanian tiers and two Kenyan ones.
 * A licence class is a pack identity, so it stays in the module and out of the public policy API
 * (ADR 0060 D6): a consumer that could name one could branch on it.
 */
object RegulatoryLicenceClasses {
    /** The Tanzanian category A licence (`TZ-TCDC-TIER3A`). */
    const val TIER3A = "TIER3A"

    /** The Tanzanian category B licence (`TZ-TCDC-TIER3B`). */
    const val TIER3B = "TIER3B"

    /** The Kenyan deposit-taking licence (`KE-SASRA-DT`). */
    const val DT = "DT"

    /** The Kenyan non-deposit-taking licence (`KE-SASRA-NWDT`). */
    const val NWDT = "NWDT"

    /** Every licence class the catalogue knows. */
    val ALL: Set<String> = setOf(TIER3A, TIER3B, DT, NWDT)
}
