package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.shares.application.query.ShareActor

/**
 * Resolves the caller of a share route from the ambient request context. It is the one builder of
 * a [ShareActor] (`ReadGateRules`).
 */
internal object ShareCaller {
    /**
     * The person and tenant of a share route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `tenant_context_required` with no caller or in the platform organisation
     */
    fun tenant(): ShareActor {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        if (actorId == null || organisationId == null) throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return ShareActor(actorId = actorId, organisationId = organisationId)
    }
}
