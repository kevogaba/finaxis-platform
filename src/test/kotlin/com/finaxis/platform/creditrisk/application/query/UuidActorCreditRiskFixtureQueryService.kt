package com.finaxis.platform.creditrisk.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.creditrisk.CreditRiskPermissionGuard
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import java.util.UUID

// A fixture for CreditRiskActorRuleTests, in the anchored credit risk query package. It is not a
// bean and nothing in production code reaches it.

/**
 * A credit risk query whose marked method takes bare ids instead of a [CreditRiskActor]. A bare id
 * can come from a path or a body, so the rule must refuse it.
 */
class UuidActorCreditRiskFixtureQueryService(
    private val guard: CreditRiskPermissionGuard,
) {
    /** Checks the named actor's permission, then answers with the tenant it was given. */
    @GatedRead
    fun read(
        actorId: UUID,
        organisationId: UUID,
    ): String {
        guard.branchVisibility(actorId, organisationId, CreditRiskPermissions.GUARANTEE_VIEW)
        return organisationId.toString()
    }
}
