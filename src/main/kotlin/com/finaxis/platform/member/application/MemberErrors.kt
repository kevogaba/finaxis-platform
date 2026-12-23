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
}
