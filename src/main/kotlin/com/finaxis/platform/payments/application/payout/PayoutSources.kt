package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutSource
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.payments.application.actingFor
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The products that ask for payouts, one for each source module (ADR 0067 M1). The application does
 * not start with two of one name, because a payout could not tell whose it is.
 */
@Component
class PayoutSources(
    sources: List<PayoutSource>,
) {
    /** Spring's own: no product may ask for payouts yet, so there may be no source at all. */
    @Autowired
    constructor(sources: ObjectProvider<PayoutSource>) : this(sources.toList())

    private val byModule = sources.associateBy { it.sourceModule }

    init {
        check(byModule.size == sources.size) { "Two payout sources answer for one module." }
    }

    /** Requires a source for [sourceModule], or a failed payout could go back nowhere. */
    fun requireKnown(sourceModule: String) {
        check(sourceModule in byModule) { "No payout source answers for $sourceModule." }
    }

    /** Whether the product of [payout] lets it be paid by [channel]. */
    fun allows(
        payout: Payout,
        channel: PayoutChannel,
    ): Boolean = byModule[payout.source.module]?.channels?.contains(channel) ?: true

    /** Tells the product of [payout] that its money did not reach the member. */
    fun returned(
        payout: Payout,
        actor: UUID,
    ) {
        val source =
            checkNotNull(byModule[payout.source.module]) {
                "No payout source answers for ${payout.source.module}."
            }
        actingFor(payout.organisationId, actor, payout.branchId) {
            source.returned(
                ReturnedPayout(
                    organisationId = payout.organisationId,
                    actorId = actor,
                    sourceReference = payout.source.reference,
                    memberId = payout.memberId,
                    branchId = payout.branchId,
                    sourceJournalId = payout.source.journalId,
                ),
            )
        }
    }
}
