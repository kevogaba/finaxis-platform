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
 * An identity document a member may register with (ADR 0060 Q3's identity parameter). The
 * `member_identity_document` key takes a list of these names (ADR 0062 P3).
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

/** A document an individual member's application holds: `individual_required_documents`. */
enum class IndividualDocument {
    /** A photograph of the member. */
    PHOTO,

    /** The member's specimen signature. */
    SIGNATURE,

    /** A scan of the identity document. */
    ID_SCAN,

    /** Proof that the entrance fee was paid. */
    PROOF_OF_PAYMENT,
}

/** A document a group or company member's application holds: `entity_required_documents`. */
enum class EntityDocument {
    /** The certificate of registration. */
    REGISTRATION_CERTIFICATE,

    /** The mandate naming who may sign. */
    MANDATE,

    /** The permission to join that the market's law asks of a group or company. */
    ADMISSION_PERMISSION,
}

/** An identifier a group or company member gives: `entity_required_identifiers`. */
enum class EntityIdentifier {
    /** The registration number. */
    REGISTRATION_NUMBER,

    /** The tax number. */
    TAX_ID,
}
