package com.finaxis.platform.member.application.exit

import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.application.MemberApplicationRelease
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.acknowledgement.MemberAcknowledgementExit
import com.finaxis.platform.member.application.kyc.KycReviewStore
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.RelationKind
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What a completed exit leaves behind, in its transaction: identifiers stop being live,
 * employments end, the open KYC review and pending acknowledgements are cancelled and, for a
 * death, each nominee is told. Related parties stay, because claims need them.
 */
@Component
class MemberExitAftermath(
    private val release: MemberApplicationRelease,
    private val kycReviews: KycReviewStore,
    private val acknowledgements: MemberAcknowledgementExit,
    private val relatedParties: MemberRelatedPartyStore,
    private val messaging: MemberMessaging,
) {
    /** Applies all of it to [member], who left by [exit]. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun apply(
        actorId: UUID,
        member: MemberRecord,
        exit: MemberExit,
    ) {
        release.exited(actorId, member)
        kycReviews.cancelOpen(member.organisationId, member.id, actorId)
        acknowledgements.cancelAll(actorId, member)
        if (exit.kind == MemberExitKind.DECEASED) tellNominees(member)
    }

    /** Each nominee is asked for on every channel; one with no address on it is skipped. */
    private fun tellNominees(member: MemberRecord) {
        relatedParties
            .current(member.organisationId, member.id)
            .filter { it.party.kind == RelationKind.NOMINEE }
            .forEach {
                messaging.request(
                    MemberMessage(
                        organisationId = member.organisationId,
                        eventCode = MemberEvents.DECEASED_NOMINEE,
                        recipientKind = RecipientKind.RELATED_PARTY,
                        recipientId = it.id,
                        dedupeKey = "${MemberEvents.DECEASED_NOMINEE}:${it.id}",
                    ),
                )
            }
    }
}
