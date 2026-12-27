package com.finaxis.platform.payments.application.till

import java.util.UUID

/** Which sessions an opening batch of the tenant takes its cash from (#574). */
interface TillOpeningStore {
    /**
     * The sessions, in ascending id, in which cash was counted in a till that has never held any
     * in the ledger, and whose excess still waits: that cash is there from before.
     */
    fun countedBeforeOpening(organisationId: UUID): List<UUID>

    /** The movements named [sourceReference], in ascending session. */
    fun movementsNamed(
        organisationId: UUID,
        sourceReference: String,
    ): List<TillMovement>
}
