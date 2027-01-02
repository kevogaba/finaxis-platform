package com.finaxis.platform.creditrisk.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor

/**
 * Resolves the caller of a credit risk route from the ambient request context. It is the one
 * builder of a [CreditRiskActor] (`ReadGateRules`).
 */
internal object CreditRiskCaller {
    /**
     * The person and tenant of a credit risk route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `tenant_context_required` with no caller or in the platform organisation
     */
    fun tenant(): CreditRiskActor {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        if (actorId == null || organisationId == null) throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return CreditRiskActor(actorId = actorId, organisationId = organisationId)
    }
}
