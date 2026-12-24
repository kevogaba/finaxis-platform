package com.finaxis.platform.notifications.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.notifications.application.template.NotificationActor

/** Resolves the caller of a template route from the ambient request context. */
internal object NotificationCaller {
    /** The person and tenant of the route; the platform organisation has no templates. */
    fun tenant(): NotificationActor {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        if (actorId == null || organisationId == null) throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return NotificationActor(actorId = actorId, organisationId = organisationId)
    }
}
