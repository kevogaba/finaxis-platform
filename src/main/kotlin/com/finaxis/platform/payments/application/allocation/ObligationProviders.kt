package com.finaxis.platform.payments.application.allocation

import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.domain.OpenObligation
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The products that take payments (ADR 0067 M1). Several may serve one [ObligationType], such as
 * fees: each then says which references are its own.
 */
@Component
class ObligationProviders(
    providers: List<ObligationProvider>,
) {
    /** Spring's own: no product may serve a type yet, so there may be no provider at all. */
    @Autowired
    constructor(providers: ObjectProvider<ObligationProvider>) : this(providers.toList())

    private val inOrder = providers.sortedBy { it.type }

    /** The provider that named [reference], or null when no product serves it. */
    fun of(
        type: ObligationType,
        reference: String,
    ): ObligationProvider? {
        val owners = inOrder.filter { it.type == type && it.owns(reference) }
        check(owners.size <= 1) { "Two obligation providers claim one reference of $type." }
        return owners.firstOrNull()
    }

    /** Everything the member can pay, in the order of the types and then of each provider. */
    fun openOf(query: ObligationQuery): List<OpenObligation> {
        val open =
            inOrder.flatMap { provider ->
                provider.obligationsOf(query).map { OpenObligation(provider.type, it) }
            }
        check(open.distinctBy { it.type to it.obligation.reference }.size == open.size) {
            "An obligation was named twice."
        }
        return open
    }

    /** The events that keep a product from taking money out of receipts clearing on [on]. */
    fun unready(
        organisationId: UUID,
        on: LocalDate,
    ): List<String> = inOrder.mapNotNull { it.unready(organisationId, on) }

    /** Where money goes that nothing was due for, or null when no product has such a place. */
    fun excessTargetOf(query: ObligationQuery): OpenObligation? =
        inOrder.firstNotNullOfOrNull { provider ->
            provider.excessTargetOf(query)?.let { OpenObligation(provider.type, it) }
        }
}
