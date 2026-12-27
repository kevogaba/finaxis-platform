package com.finaxis.platform.payments.application.allocation

import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.domain.OpenObligation
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

/**
 * The products that take payments, one for each [ObligationType] (ADR 0067 M1). The application
 * does not start with two providers of one type, because a receipt could not tell them apart.
 */
@Component
class ObligationProviders(
    providers: List<ObligationProvider>,
) {
    /** Spring's own: no product may serve a type yet, so there may be no provider at all. */
    @Autowired
    constructor(providers: ObjectProvider<ObligationProvider>) : this(providers.toList())

    private val byType = providers.associateBy { it.type }

    init {
        check(byType.size == providers.size) { "Two obligation providers serve one type." }
    }

    /** The provider of [type], or null when no product serves it yet. */
    fun of(type: ObligationType): ObligationProvider? = byType[type]

    /** Everything the member can pay, in the order of the types and then of each provider. */
    fun openOf(query: ObligationQuery): List<OpenObligation> =
        byType.values.sortedBy { it.type }.flatMap { provider ->
            val open = provider.obligationsOf(query)
            check(open.distinctBy { it.reference }.size == open.size) {
                "The provider of ${provider.type} named an obligation twice."
            }
            open.map { OpenObligation(provider.type, it) }
        }

    /** Where money goes that nothing was due for, or null when no product has such a place. */
    fun excessTargetOf(query: ObligationQuery): OpenObligation? =
        byType.values.sortedBy { it.type }.firstNotNullOfOrNull { provider ->
            provider.excessTargetOf(query)?.let { OpenObligation(provider.type, it) }
        }
}
