package com.finaxis.platform.regulatory.adapter.inbound.web

import com.finaxis.platform.common.application.WrongContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.regulatory.application.query.RegulatoryActor
import java.util.UUID

/**
 * The caller of a tenant route: the person and the tenant they act in (#513, decision L).
 *
 * @property actor the authenticated person, as the regulatory queries take it
 * @property organisationId the caller's active organisation, never the platform organisation
 */
internal data class TenantCallerIds(
    val actor: RegulatoryActor,
    val organisationId: UUID,
)

/**
 * Resolves the caller of a regulatory route from the ambient request context, which the security
 * configuration installs from the authenticated principal (#513, decision L). A platform route
 * needs the platform organisation; a tenant route needs any other organisation. The lookup is
 * this object's own: lifecycle's `CallerContextResolver` is internal to lifecycle, and regulatory
 * does not depend on it.
 *
 * It is a Kotlin `object`, neither a bean nor an interface, so `ReadGateRules` admits it with no
 * allowlist entry.
 */
internal object RegulatoryCaller {
    /**
     * The person of a platform route, as the regulatory queries take it (see [platformActorId]).
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `platform_context_required` as [platformActorId] does
     */
    fun platformActor(): RegulatoryActor = RegulatoryActor(platformActorId())

    /**
     * The person of a platform route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `platform_context_required` when there is no caller or the caller is not in the platform
     *   organisation
     */
    fun platformActorId(): UUID {
        val (actorId, organisationId) = ambient() ?: throw WrongContext.platformRequired()
        if (organisationId != PlatformOrganisation.ID) throw WrongContext.platformRequired()
        return actorId
    }

    /**
     * The person and tenant of a tenant route.
     *
     * @throws com.finaxis.platform.common.application.ForbiddenOperationException
     *   `tenant_context_required` when there is no caller or when the caller
     *   is in the platform organisation
     */
    fun tenant(): TenantCallerIds {
        val (actorId, organisationId) = ambient() ?: throw WrongContext.tenantRequired()
        if (organisationId == PlatformOrganisation.ID) throw WrongContext.tenantNotPlatform()
        return TenantCallerIds(actor = RegulatoryActor(actorId), organisationId = organisationId)
    }

    /** The actor and the active organisation of the ambient request, when both are present. */
    private fun ambient(): Pair<UUID, UUID>? {
        val request = RequestContexts.current()
        val actorId = request?.actor?.userId
        val organisationId = request?.tenant?.organisationId
        return if (actorId != null && organisationId != null) actorId to organisationId else null
    }
}
