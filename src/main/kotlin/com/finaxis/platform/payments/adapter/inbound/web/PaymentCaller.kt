package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.payments.application.query.PaymentActor

/**
 * Resolves the caller of a payments route from the ambient request context. It is the one
 * builder of a [PaymentActor] (`ReadGateRules`).
 */
internal object PaymentCaller {
    /**
     * The person and tenant of a payments route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `tenant_context_required` with no caller or in the platform organisation
     */
    fun tenant(): PaymentActor {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        if (actorId == null || organisationId == null) throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return PaymentActor(actorId = actorId, organisationId = organisationId)
    }
}
