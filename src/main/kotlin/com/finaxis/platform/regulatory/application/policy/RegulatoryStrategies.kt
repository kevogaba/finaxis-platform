package com.finaxis.platform.regulatory.application.policy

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
 * The source that verifies a member's identity (ADR 0062 D8). The `identity_verification_source`
 * key takes one of these names.
 */
enum class IdentityVerificationSource {
    /** The Tanzanian national identification authority's service. */
    NIDA,

    /** The Kenyan integrated population registration service. */
    IPRS,

    /** An officer checks a document by hand. */
    MANUAL,
}
