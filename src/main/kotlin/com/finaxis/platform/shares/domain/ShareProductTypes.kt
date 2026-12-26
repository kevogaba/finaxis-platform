package com.finaxis.platform.shares.domain

/** Whether every member must hold the product's shares; `V101`'s `chk_share_product_class`. */
enum class ShareClass {
    /** Every member holds the minimum the by-laws set. */
    COMPULSORY,

    /** Held by choice. */
    VOLUNTARY,
}

/** When a member's shares may be paid back; `V101`'s `chk_share_product_version_refund_rule`. */
enum class ShareRefundRule {
    /** When the member leaves, where the pack allows it. */
    AT_EXIT,

    /** Never: a leaving member transfers them. */
    NEVER,
}

/** The states of a product version (ADR 0064 S11); `V101`'s `chk_share_product_version_status`. */
enum class ShareVersionStatus {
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
