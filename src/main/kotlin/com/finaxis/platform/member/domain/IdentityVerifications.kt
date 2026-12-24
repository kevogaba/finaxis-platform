package com.finaxis.platform.member.domain

/** What a check of a member identifier found. */
enum class VerificationOutcome(
    /** What the identifier's own state becomes. */
    val status: VerificationStatus,
) {
    /** The identifier was found true. */
    VERIFIED(VerificationStatus.VERIFIED),

    /** It could not be confirmed. */
    NOT_VERIFIED(VerificationStatus.FAILED),
}

/** The document an officer saw. */
enum class DocumentSeen {
    /** A national identity card. */
    NATIONAL_ID_CARD,

    /** A passport. */
    PASSPORT,

    /** A certificate of registration. */
    REGISTRATION_CERTIFICATE,

    /** A tax authority's certificate. */
    TAX_CERTIFICATE,
}

/** Why `MANUAL` replaced the source the tenant's pack names. */
enum class FallbackReason {
    /** No adapter for the pack's source is configured. */
    SOURCE_NOT_CONFIGURED,

    /** The source did not answer; no live adapter reports it yet. */
    SOURCE_UNAVAILABLE,
}
