package com.finaxis.platform.iam.domain

/**
 * The status of one authority limit row (ERD "Column definitions for the #508 table"; ADR 0060 K).
 * The edges are guarded by the service, not by a transition log: `PENDING` is proposed, and a
 * second person moves it to `APPROVED` or `REJECTED`, or the proposer to `WITHDRAWN`. An approval
 * closes the predecessor it supersedes to `SUPERSEDED`.
 */
enum class AuthorityLimitStatus { PENDING, APPROVED, REJECTED, WITHDRAWN, SUPERSEDED }

/** Whose limit a row is: the holders of one role (Q11), or one user, who replaces the roles. */
enum class AuthoritySubjectType { ROLE, USER }

/**
 * The permission codes of the authority limit section (ERD "Permissions: the 42000000-... block";
 * ids 011 to 013). Propose and approve each imply [VIEW] (ADR 0030).
 */
object AuthorityLimitPermissions {
    /** Reads the limits of the tenant. */
    const val VIEW = "authority_limit.view"

    /** Proposes a limit, and withdraws one's own proposal. */
    const val PROPOSE = "authority_limit.propose"

    /** Approves or rejects a limit another person proposed (and the self rule of Q12 applies). */
    const val APPROVE = "authority_limit.approve"
}
