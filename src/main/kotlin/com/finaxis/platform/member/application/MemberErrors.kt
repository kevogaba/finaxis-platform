package com.finaxis.platform.member.application

/** The stable error codes of the member register. */
object MemberErrors {
    /** Only an individual is captured until #541. */
    const val MEMBER_TYPE_NOT_SUPPORTED = "member.member_type_not_supported"

    /** The home branch is not a branch of the tenant in `ACTIVE`. */
    const val HOME_BRANCH_NOT_ACTIVE = "member.home_branch_not_active"

    /** The language is not one the tenant's regulatory pack supports. */
    const val LANGUAGE_NOT_SUPPORTED = "member.language_not_supported"

    /** The tenant has no business date to read the pack at. */
    const val BUSINESS_DATE_MISSING = "member.business_date_missing"

    /** Two addresses of one type. */
    const val DUPLICATE_ADDRESS_TYPE = "member.duplicate_address_type"

    /** The names together exceed the display name. */
    const val DISPLAY_NAME_TOO_LONG = "member.display_name_too_long"

    /** Only the author amends a draft. */
    const val NOT_AUTHOR = "member.not_author"

    /** Only a draft is amended. */
    const val NOT_DRAFT = "member.not_draft"

    /** The member changed since the caller read it. */
    const val STALE = "member.stale"

    /** A value without the general shape of its type. */
    const val IDENTIFIER_INVALID = "member.identifier_invalid"

    /** Two identifiers of one type. */
    const val IDENTIFIER_TYPE_REPEATED = "member.identifier_type_repeated"

    /** A type this kind of member does not hold. */
    const val IDENTIFIER_TYPE_NOT_ALLOWED = "member.identifier_type_not_allowed"

    /** An expiry date on a type that does not expire. */
    const val IDENTIFIER_EXPIRY_NOT_ALLOWED = "member.identifier_expiry_not_allowed"

    /** The captor or a submitter checks their own application. */
    const val VERIFIER_IS_MAKER = "member.verifier_is_maker"

    /** Only a submitted member's identity is checked. */
    const val NOT_SUBMITTED = "member.not_submitted"

    /** A phone number or email address is not checked against a document. */
    const val IDENTIFIER_NOT_VERIFIABLE = "member.identifier_not_verifiable"

    /** A document that does not prove this kind of identifier. */
    const val DOCUMENT_NOT_MATCHING = "member.document_not_matching"

    /** `VERIFIED` without the number typed from the document. */
    const val DOCUMENT_NUMBER_REQUIRED = "member.document_number_required"

    /** The number typed is not the one recorded. */
    const val IDENTIFIER_MISMATCH = "member.identifier_mismatch"

    /** Another member holds the value live. */
    const val IDENTIFIER_DUPLICATE = "member.identifier_duplicate"
}
