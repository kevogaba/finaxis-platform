package com.finaxis.platform.notifications

import java.time.Instant
import java.util.UUID

/** Welcomes people who became members of an organisation. */
fun interface WelcomeEmails {
    /** Queues the email once for the activation at [activatedAt], however often it is asked. */
    fun schedule(
        organisationId: UUID,
        membershipId: UUID,
        userId: UUID,
        activatedAt: Instant,
    )
}
