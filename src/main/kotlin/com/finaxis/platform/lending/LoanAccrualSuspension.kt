package com.finaxis.platform.lending

import java.util.UUID

/**
 * Stops the interest of a loan that is not expected to be paid, and lets it run again (#612, ADR
 * 0069 N7). Whoever classifies loans calls it, inside the transaction of its own decision; it
 * checks no permission. What was earned before stays owed. The days without interest are not
 * earned later.
 */
interface LoanAccrualSuspension {
    /** The loan earns nothing from today on. Nothing changes when it already does not. */
    fun suspend(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
    )

    /** The loan earns again from today on. Nothing changes when it already does. */
    fun resume(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
    )
}
