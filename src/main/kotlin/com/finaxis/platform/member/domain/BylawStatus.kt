package com.finaxis.platform.member.domain

/** The states of a by-law version (ADR 0062 P13); `V77`'s `chk_bylaw_policy_version_status`. */
enum class BylawStatus {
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
