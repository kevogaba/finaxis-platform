package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.lending.application.query.LendingActor

/**
 * Resolves the caller of a lending route from the ambient request context. It is the one builder of
 * a [LendingActor] (`ReadGateRules`).
 */
internal object LendingCaller {
    /**
     * The person and tenant of a lending route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `tenant_context_required` with no caller or in the platform organisation
     */
    fun tenant(): LendingActor {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        if (actorId == null || organisationId == null) throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return LendingActor(actorId = actorId, organisationId = organisationId)
    }
}
