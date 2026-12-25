package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.domain.MemberAuditActions
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/** Withdraws what a member who left was still asked to agree to. */
@Component
class MemberAcknowledgementExit(
    private val store: MemberAcknowledgementStore,
    private val recorder: AcknowledgementRecorder,
    private val clock: Clock,
) {
    /** Cancels every pending request, destroying a waiting signed form. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun cancelAll(
        actorId: UUID,
        member: MemberRecord,
    ) {
        val pending =
            store
                .allOfMember(member.organisationId, member.id)
                .filter { it.status == AcknowledgementStatus.PENDING }
        pending.forEach {
            val held = checkNotNull(store.lock(member.organisationId, it.id))
            if (held.status == AcknowledgementStatus.PENDING) {
                recorder.discardForm(actorId, member, held)
                val cancelled =
                    store.update(
                        held,
                        held.copy(
                            status = AcknowledgementStatus.CANCELLED,
                            decidedAt = clock.instant(),
                        ),
                        actorId,
                    )
                recorder.record(
                    MemberAuditActions.ACKNOWLEDGEMENT_CANCEL,
                    actorId,
                    member,
                    cancelled,
                )
            }
        }
    }
}
