package com.finaxis.platform.shares

import java.util.UUID

/**
 * Whether a tenant wants a second person on the reversal of a share movement (ADR 0064 S19),
 * implemented where the tenant's settings live: an ordinary setting, off until it stores `true`.
 */
fun interface ShareReversalControls {
    /**
     * Whether a reversal in [organisationId] is a request a second person approves. It holds the
     * organisation row `FOR SHARE` until the caller's transaction ends. Requires a transaction.
     */
    fun requiresSecondPerson(organisationId: UUID): Boolean
}
