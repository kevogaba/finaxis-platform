package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningSubledgerDetail

/**
 * The one place an [OpeningSubledgerDetail] is resolved for an opening batch (#520, ADR 0061 B5).
 *
 * It is the opening-batch twin of `SubledgerProofProviderRegistry`, and checks the same thing at
 * the same moment: ownership of a control class is exclusive, so two providers claiming one
 * [ControlSubledgerKind] mean the batch has no single owner to ask. The check runs once, when the
 * bean is constructed, so a contested registration fails context startup rather than the
 * approval that needed it.
 *
 * A class with no provider is not a defect here: [providerFor] answers null and
 * [OpeningDetailCheck] refuses a batch that names that class, with
 * `accounting.opening_subledger_detail_unavailable`.
 */
class OpeningDetailRegistry(
    providers: List<OpeningSubledgerDetail>,
) {
    /** Every registered provider, those that open last after the others. */
    val providers: List<OpeningSubledgerDetail> = providers.sortedBy { it.opensLast }

    private val byKind: Map<ControlSubledgerKind, OpeningSubledgerDetail>

    init {
        val contested =
            providers
                .groupBy { it.kind }
                .filterValues { it.size > 1 }
                .keys
        require(contested.isEmpty()) {
            "control classes $contested are claimed by more than one opening detail provider; " +
                "ownership of a subsidiary ledger must be exclusive"
        }
        byKind = providers.associateBy { it.kind }
    }

    /** The provider that owns [kind], or null when no module answers for it yet. */
    fun providerFor(kind: ControlSubledgerKind): OpeningSubledgerDetail? = byKind[kind]
}
