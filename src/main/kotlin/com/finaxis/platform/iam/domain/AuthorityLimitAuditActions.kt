package com.finaxis.platform.iam.domain

/**
 * The audit actions of the authority limit lifecycle (ADR 0060 W5, Q12; decision O of the #508
 * plan). The HIGH-risk coverage test reads the constants of this object, so it stays in a file
 * whose name ends in `AuditActions`.
 *
 * Audit rows hold no values: no amount, currency or date (decision O). The change rows of the
 * configuration change log hold them.
 */
object AuthorityLimitAuditActions {
    /** A limit was proposed (`authority_limit.propose`). */
    const val PROPOSE = "authority_limit.propose"

    /** A limit was approved, superseding its predecessor when there was one. */
    const val APPROVE = "authority_limit.approve"

    /** A proposal was rejected, with a reason whose length is recorded. */
    const val REJECT = "authority_limit.reject"

    /** A proposer withdrew a pending proposal. */
    const val WITHDRAW = "authority_limit.withdraw"

    /** The resource type every authority limit audit row names. */
    const val RESOURCE = "AUTHORITY_LIMIT"
}
