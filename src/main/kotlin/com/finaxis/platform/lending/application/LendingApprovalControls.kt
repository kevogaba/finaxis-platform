package com.finaxis.platform.lending.application

import java.util.UUID

/**
 * The acts of lending whose second person a tenant may switch off (ADR 0069 N14). No
 * decision to lend and no payout is among them: nobody can switch those off (O2).
 */
enum class LendingApprovalAct {
    /** The approval of a policy that says who approves which loans. */
    POLICY,

    /** The terms of a loan product. */
    PRODUCT,

    /** An entry of the insider register, and its end. */
    INSIDER,

    /** A core capital figure. */
    CORE_CAPITAL,

    /** What a member need not pay of a loan after all. */
    WAIVER,
}

/** Whether a tenant keeps the second person on an act of the set-up (ADR 0066). */
fun interface LendingApprovalControls {
    /**
     * Whether [act] refuses the person who asked for it in [organisationId]. It holds the
     * organisation row `FOR SHARE` until the caller's transaction ends, so an approval never acts
     * on a value that a committed change replaced. Requires a transaction.
     */
    fun requiresSecondPerson(
        organisationId: UUID,
        act: LendingApprovalAct,
    ): Boolean
}
