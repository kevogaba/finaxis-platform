package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.deposits.application.query.DepositActor

/**
 * Resolves the caller of a deposit route from the ambient request context. It is the one builder of
 * a [DepositActor] (`ReadGateRules`).
 */
internal object DepositCaller {
    /**
     * The person and tenant of a deposit route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `tenant_context_required` with no caller or in the platform organisation
     */
    fun tenant(): DepositActor {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        if (actorId == null || organisationId == null) throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return DepositActor(actorId = actorId, organisationId = organisationId)
    }
}
