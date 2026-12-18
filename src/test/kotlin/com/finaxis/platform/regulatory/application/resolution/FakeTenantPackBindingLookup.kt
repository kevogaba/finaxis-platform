package com.finaxis.platform.regulatory.application.resolution

import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An in-memory [TenantPackBindingLookup] for the resolution tests (#510, decision G). The real
 * binding table is #512's; a test that needs bindings builds the policy service by hand over this
 * fake. [bind] adds a window, [clear] removes an organisation's windows, so a test can change a
 * binding between two calls and see the change without any eviction.
 */
internal class FakeTenantPackBindingLookup : TenantPackBindingLookup {
    private data class Binding(
        val organisationId: UUID,
        val packId: UUID,
        val from: LocalDate,
        val to: LocalDate?,
    )

    private val bindings = CopyOnWriteArrayList<Binding>()

    /** Binds [organisationId] to [packId] from [from], to [to] inclusive or open-ended. */
    fun bind(
        organisationId: UUID,
        packId: UUID,
        from: LocalDate,
        to: LocalDate? = null,
    ) {
        bindings.add(Binding(organisationId, packId, from, to))
    }

    /** Removes every window of [organisationId]. */
    fun clear(organisationId: UUID) {
        bindings.removeIf { it.organisationId == organisationId }
    }

    override fun boundPackId(
        organisationId: UUID,
        businessDate: LocalDate,
    ): UUID? =
        bindings
            .lastOrNull {
                it.organisationId == organisationId &&
                    it.from <= businessDate &&
                    (it.to == null || businessDate <= it.to)
            }?.packId
}
