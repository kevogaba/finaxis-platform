package com.finaxis.platform.architecture.fixtures.paymentactor.adapter.inbound

import com.finaxis.platform.payments.application.query.PaymentActor
import java.util.UUID

/**
 * Non-compliant: an inbound adapter that builds a payment actor from ids the request names.
 * `PaymentActorRuleTests` must refuse it: only `PaymentCaller` builds an actor, from the
 * authenticated request.
 */
class ForgesPaymentActorFixtureController {
    /** Builds the actor from raw ids, so any person and any tenant could be named. */
    fun read(
        rawActorId: String,
        rawTenantId: String,
    ): PaymentActor = PaymentActor(UUID.fromString(rawActorId), UUID.fromString(rawTenantId))
}
