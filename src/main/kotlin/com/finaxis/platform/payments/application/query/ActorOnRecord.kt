package com.finaxis.platform.payments.application.query

import java.util.UUID

/**
 * The person a stored act names, for the work that finishes it with no request of its own: a job
 * that goes on with what they were allowed to start. The id must come from the tenant's own stored
 * row, never from a caller, so the architecture rule lists who may ask for one and refuses every
 * web adapter.
 */
object ActorOnRecord {
    /** [actorId], as the row of [organisationId] names them. */
    fun of(
        actorId: UUID,
        organisationId: UUID,
    ): PaymentActor = PaymentActor(actorId, organisationId)
}
