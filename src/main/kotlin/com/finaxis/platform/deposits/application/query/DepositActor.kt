package com.finaxis.platform.deposits.application.query

import java.util.UUID

/**
 * The person a deposit operation acts for and the tenant they act in, typed so that both can only
 * come from the authenticated request. Only `DepositCaller` (the web adapter) builds one, and
 * `ReadGateRules` refuses every other constructor call and copy.
 *
 * @property actorId the authenticated person every check is made for
 * @property organisationId the caller's active organisation, never the platform organisation
 */
data class DepositActor(
    val actorId: UUID,
    val organisationId: UUID,
)
