package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The `@GatedRead` reads of a tenant's regulatory bindings for the platform (#513, rows 13 and 14).
 *
 * Both reads need `regulatory_pack.view` in the platform organisation (decision J), checked before
 * any lookup. An organisation that does not exist is `regulatory.binding_tenant_not_found`; the
 * platform organisation exists and lists an empty page, since it holds no binding.
 */
@Service
class RegulatoryBindingQueryService(
    private val permissions: RegulatoryPermissionGuard,
    private val bindings: BindingQueryStore,
) {
    /** One page of [organisationId]'s bindings, newest request first, optionally by [status]. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: RegulatoryActor,
        organisationId: UUID,
        status: RegulatoryBindingStatus?,
        page: Int,
        size: Int,
    ): RegulatoryPage<BindingView> {
        permissions.requirePlatformPermission(actor.actorId, RegulatoryPermissions.PACK_VIEW)
        requireValidPage(page, size)
        requireTenant(organisationId)
        return bindings.listBindings(organisationId, status, RegulatoryPageRequest(page, size))
    }

    /** The binding [bindingId] of [organisationId]; a binding of another tenant is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: RegulatoryActor,
        organisationId: UUID,
        bindingId: UUID,
    ): BindingView {
        permissions.requirePlatformPermission(actor.actorId, RegulatoryPermissions.PACK_VIEW)
        requireTenant(organisationId)
        return bindings.findBinding(organisationId, bindingId)
            ?: throw RegulatoryBindingErrors.bindingNotFound
    }

    /** Refuses an organisation that does not exist with the named 404. */
    private fun requireTenant(organisationId: UUID) {
        if (!bindings.organisationExists(organisationId)) {
            throw RegulatoryBindingErrors.tenantNotFound
        }
    }
}
