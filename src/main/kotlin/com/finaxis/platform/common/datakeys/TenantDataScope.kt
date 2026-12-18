package com.finaxis.platform.common.datakeys

import com.finaxis.platform.common.context.RequestContexts
import java.util.UUID

/**
 * The tenant whose data the current thread may encrypt or decrypt (#505, ADR 0060 decision B).
 *
 * An explicit [within] scope is the one that counts when it is set: a platform request acting on a
 * tenant and a background job open it for the tenant they work on, so their tenant's key is used
 * and no other. With no explicit scope, the request context's tenant is the one allowed. Any other
 * tenant, and no tenant at all, is refused, so a platform caller cannot reach a tenant's key by
 * accident.
 */
object TenantDataScope {
    private val scope = ThreadLocal<UUID?>()

    /** Runs [block] inside the tenant [organisationId]'s scope, then restores the old scope. */
    fun <T> within(
        organisationId: UUID,
        block: () -> T,
    ): T {
        val previous = scope.get()
        scope.set(organisationId)
        return try {
            block()
        } finally {
            if (previous == null) scope.remove() else scope.set(previous)
        }
    }

    /** The explicit scope of the current thread, if one is open. */
    fun current(): UUID? = scope.get()

    /**
     * Refuses unless the tenant [organisationId] is the explicit scope, or, with no explicit scope,
     * the request context's tenant.
     *
     * @throws TenantDataContextException when the tenant's data is not usable here.
     */
    fun requireUsableFor(organisationId: UUID) {
        val explicit = scope.get()
        val usable =
            if (explicit != null) {
                explicit == organisationId
            } else {
                RequestContexts.current()?.tenant?.organisationId == organisationId
            }
        if (!usable) {
            throw TenantDataContextException(
                "Tenant data of $organisationId is not usable in this context.",
            )
        }
    }
}
