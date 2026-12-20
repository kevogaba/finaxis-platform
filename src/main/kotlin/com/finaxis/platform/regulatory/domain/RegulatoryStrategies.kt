package com.finaxis.platform.regulatory.domain

/**
 * How a date that falls on a non-business day moves (ADR 0060 D6). The catalogue's
 * `business_day_convention` key takes one of these names; #507's calendar implements each.
 */
enum class BusinessDayConvention {
    /** Move to the next business day. */
    FOLLOWING,

    /** Move to the next business day unless that crosses a month end, then move back. */
    MODIFIED_FOLLOWING,

    /** Move to the previous business day. */
    PRECEDING,

    /** Move to the previous business day unless that crosses a month start, then move forward. */
    MODIFIED_PRECEDING,

    /** Leave the date as it falls, business day or not. */
    UNADJUSTED,
}

/**
 * The identity document a member registers with (ADR 0060 Q3's identity parameter). The
 * `member_identity_document` key takes one of these names; E2 extends the set with members.
 */
enum class MemberIdentityDocument {
    /** A national identity number. */
    NATIONAL_ID,

    /** A passport. */
    PASSPORT,
}

/**
 * The licence classes of ADR 0060 D2 as amended by Q10: two Tanzanian tiers and two Kenyan ones.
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
