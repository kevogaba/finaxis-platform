package com.finaxis.platform.payments

import java.time.LocalDate
import java.util.UUID

/** The last days to settle something unexplained; null where the tenant's pack gives none. */
data class PaymentDeadline(
    /** The last day to settle it in time. */
    val resolveBy: LocalDate?,
    /** The last day before management has to hear of it. */
    val escalateOn: LocalDate?,
)

/**
 * How long unexplained money may wait (#577, ADR 0067 D5): the pack's days, counted in business
 * days of the branch. Implemented where the pack and the business calendar are both known.
 */
fun interface PaymentDeadlines {
    /** The deadlines of what was opened in [branchId] on [openedOn]. */
    fun of(
        organisationId: UUID,
        branchId: UUID,
        openedOn: LocalDate,
    ): PaymentDeadline
}
