package com.finaxis.platform.shares.application

import java.util.UUID

/** The shares acts whose second person a tenant may switch off (ADR 0064 S19). */
enum class ShareApprovalAct {
    /** The approval of a share product's terms. */
    PRODUCT_TERMS,

    /** The reversal of a share movement; off until a tenant switches it on. */
    MOVEMENT_REVERSAL,

    /** The transfer of shares to another member. */
    TRANSFER,

    /** The offset of shares against a loan. */
    OFFSET,

    /** The approval of a dividend, and its reversal. */
    DIVIDEND,
}

/**
 * Whether a tenant keeps the second person on a shares approval (ADR 0064 S19, ADR 0065).
 */
interface ShareApprovalControls {
    /**
     * Whether [act] refuses the person who asked for it in [organisationId]. It holds the
     * organisation row `FOR SHARE` until the caller's transaction ends, so an approval never acts
     * on a value that a committed change replaced. Requires a transaction.
     */
    fun requiresSecondPerson(
        organisationId: UUID,
        act: ShareApprovalAct,
    ): Boolean
}
