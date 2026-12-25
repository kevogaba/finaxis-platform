package com.finaxis.platform.member.application.dormancy

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberMove
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStateChange
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.status.MemberStatusRequestStore
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Makes one member dormant, as the system actor, and tells them. It asks no permission and has no
 * second person: [MemberDormancyDaily] is its one caller, and no route sets dormancy.
 */
@Component
class MemberDormancyMarker(
    private val members: MemberStore,
    private val requests: MemberStatusRequestStore,
    private val clock: MemberDormancyClock,
    private val stateChange: MemberStateChange,
    private val auditService: AuditService,
) {
    /**
     * Judges the member again under their row lock, in a transaction of its own, and answers
     * whether they became dormant. A member who is no longer `ACTIVE`, or has a status change
     * waiting for its second person, is left alone, so a second run changes nothing.
     */
    @Transactional
    fun mark(
        rule: DormancyRule,
        memberId: UUID,
    ): Boolean {
        val member = stillDue(rule, memberId) ?: return false
        val dormant =
            stateChange.apply(
                SystemActor.ID,
                member,
                MemberMove(
                    transition = MemberTransition.MARK_DORMANT,
                    // Dormancy states no reason; an earlier act's must not read as this one's.
                    desired = member.copy(statusReason = null),
                    event = MemberEvents.DORMANT,
                ),
            )
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.DORMANCY_MARK,
                SystemActor.ID,
                dormant,
            ),
        )
        return true
    }

    private fun stillDue(
        rule: DormancyRule,
        memberId: UUID,
    ): MemberRecord? =
        members.lock(rule.organisationId, memberId, null)?.takeIf {
            it.status == MemberStatus.ACTIVE &&
                it.erasedAt == null &&
                !requests.hasPending(rule.organisationId, memberId) &&
                clock
                    .due(rule, listOf(DormancyCandidate(memberId, checkNotNull(it.admittedOn))))
                    .isNotEmpty()
        }
}
