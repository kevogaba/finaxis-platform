package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.member.application.query.MemberActor

/**
 * Resolves the caller of a member route from the ambient request context. It is the one builder of
 * a [MemberActor] (`ReadGateRules`), and a Kotlin `object`, so no allowlist entry is needed.
 */
internal object MemberCaller {
    /**
     * The person and tenant of a member route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `tenant_context_required` with no caller or in the platform organisation
     */
    fun tenant(): MemberActor {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        if (actorId == null || organisationId == null) throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return MemberActor(actorId = actorId, organisationId = organisationId)
    }
}
