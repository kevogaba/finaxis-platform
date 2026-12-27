package com.finaxis.platform.payments.application.query

import java.util.UUID

/**
 * The person a payments operation acts for and the tenant they act in, typed so that both can only
 * come from the authenticated request. Only `PaymentCaller` (the web adapter) builds one, or
 * [ActorOnRecord] for a job that finishes a stored act; `ReadGateRules` refuses every other
 * constructor call and copy.
 *
 * @property actorId the authenticated person every check is made for
 * @property organisationId the caller's active organisation, never the platform organisation
 */
data class PaymentActor(
    val actorId: UUID,
    val organisationId: UUID,
)
