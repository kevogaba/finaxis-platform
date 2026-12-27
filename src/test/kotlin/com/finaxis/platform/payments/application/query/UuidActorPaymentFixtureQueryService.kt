package com.finaxis.platform.payments.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.domain.PaymentPermissions
import java.util.UUID

// A fixture for PaymentActorRuleTests, in the anchored payment query package. It is not a bean and
// nothing in production code reaches it.

/**
 * A payment query whose marked method takes bare ids instead of a [PaymentActor]. A bare id can
 * come from a path or a body, so the rule must refuse it.
 */
class UuidActorPaymentFixtureQueryService(
    private val guard: PaymentPermissionGuard,
) {
    /** Checks the named actor's permission, then answers with the tenant it was given. */
    @GatedRead
    fun read(
        actorId: UUID,
        organisationId: UUID,
    ): String {
        guard.requireTenantPermission(actorId, organisationId, PaymentPermissions.SETTLEMENT_VIEW)
        return organisationId.toString()
    }
}
