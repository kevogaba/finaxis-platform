package com.finaxis.platform.deposits.domain

/**
 * Which of the two ledgers a deposit belongs to (ADR 0068 D1, D3); it never changes. Only
 * [FamilyPolicy] may ask which one it is.
 */
enum class DepositFamily {
    /** Non-withdrawable member deposits, which back loans and are refunded on leaving. */
    BOSA,

    /** Withdrawable savings and term deposits. */
    FOSA,
}

/** What a product is, as the pack's `deposit_product_types_allowed` names it (ADR 0068 N1). */
enum class DepositProductType {
    /** Non-withdrawable member deposits: the one type of [DepositFamily.BOSA]. */
    MEMBER_DEPOSIT,

    /** Everyday savings. */
    ORDINARY,

    /** Savings towards an amount and a date. */
    TARGET,

    /** Savings for a child, held by a member. */
    CHILDREN,

    /** Savings withdrawn in some months of the year only. */
    HOLIDAY,

    /** Money for a stated number of months. */
    FIXED,

    /** Money paid back after notice. */
    CALL,
}

/** How a rate table applies to a balance (`chk_deposit_product_version_tier_method`). */
enum class TierMethod {
    /** The whole balance earns the rate of the tier it falls in. */
    WHOLE,

    /** Each part of the balance earns its own tier's rate. */
    SLICE,
}

/** How a day's interest is taken from a yearly rate (`chk_deposit_product_version_day_count`). */
enum class DayCount {
    /** A day is one 365th of a year. */
    ACTUAL_365,

    /** A day is one 360th of a year. */
    ACTUAL_360,

    /** A day is one 365th, or one 366th in a leap year. */
    ACTUAL_ACTUAL,
}

/** When a product's interest is paid (`chk_deposit_product_version_interest_payment`). */
enum class InterestPayment {
    /** The product earns none. */
    NONE,

    /** At the end of each month. */
    MONTHLY,

    /** At the end of each quarter. */
    QUARTERLY,

    /** Once a year. */
    YEARLY,

    /** When the term ends. */
    AT_MATURITY,
}

/** The states of a product version; `V126`'s `chk_deposit_product_version_status`. */
enum class DepositVersionStatus {
    /** Proposed, awaiting a second person. */
    PENDING,

    /** In force from its start until a successor supersedes it. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Given up by its proposer. */
    WITHDRAWN,

    /** Replaced by a later version; still governs its own window. */
    SUPERSEDED,
}
