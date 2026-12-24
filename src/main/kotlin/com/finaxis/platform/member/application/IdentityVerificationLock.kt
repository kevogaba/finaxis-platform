package com.finaxis.platform.member.application

import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** Which member a check is about to change. */
data class MemberToVerify(
    val memberId: UUID,
    val rowVersion: Long,
)

/**
 * What a check holds first: the `SUBMITTED` member's row, and the right to check it (ADR 0062
 * D8). Neither the person who captured the member nor anyone who submitted it may.
 */
@Component
class IdentityVerificationLock(
    private val applications: MemberApplicationLock,
) {
    /**
     * Locks the member row. The authorised combined lookup (ADR 0030 point 6): [visibility],
     * where the caller may verify, is learnt before the row is read.
     */
    fun lock(
        actor: MemberActor,
        visibility: MemberBranchVisibility,
        target: MemberToVerify,
    ): MemberRecord {
        val member = applications.lock(actor, visibility, target.memberId)
        applications.requireSecondPerson(
            actor,
            member,
            MemberAuditActions.IDENTIFIER_VERIFY,
            MemberErrors.VERIFIER_IS_MAKER,
        )
        applications.requireState(
            member,
            ExpectedState(
                target.rowVersion,
                setOf(MemberStatus.SUBMITTED),
                MemberErrors.NOT_SUBMITTED,
                "Only a submitted member's identity is checked.",
            ),
        )
        return member
    }

    /**
     * Records a refused check of [member], with the [facts] of what was checked; the row survives
     * the caller's rollback.
     */
    fun deny(
        actorId: UUID,
        member: MemberRecord,
        code: String,
        facts: Map<String, Any> = emptyMap(),
    ) {
        applications.deny(MemberAuditActions.IDENTIFIER_VERIFY, actorId, member, code, facts)
    }
}
