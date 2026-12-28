package com.finaxis.platform.deposits.application

import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import java.util.UUID

/**
 * Runs [block] for [actorId], at [branchId] or for the whole of [organisationId]. A background job
 * has no request, and accounting posts only what agrees with the context it is posted in.
 */
internal fun <T> actingFor(
    organisationId: UUID,
    actorId: UUID,
    branchId: UUID? = null,
    block: () -> T,
): T =
    RequestContexts.with(
        RequestContext(
            tenant = TenantContext(organisationId),
            branch = branchId?.let { BranchContext(it) },
            actor =
                ActorContext(
                    userId = actorId,
                    externalSubject = null,
                    username = null,
                    email = null,
                ),
        ),
        block,
    )
