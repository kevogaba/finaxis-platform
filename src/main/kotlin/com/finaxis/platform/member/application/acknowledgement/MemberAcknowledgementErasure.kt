package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.member.application.privacy.MemberDataEraser
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/**
 * Erases what a member's requests hold (ADR 0062 P15): a pending one is withdrawn. The rows hold
 * no name, text or amount, so they stay as the record of what was agreed; a signed form is
 * destroyed with the member's other documents.
 */
@Component
class MemberAcknowledgementErasure(
    private val store: MemberAcknowledgementStore,
    private val clock: Clock,
) : MemberDataEraser {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) = store.cancelPending(organisationId, memberId, clock.instant(), actorId)
}
