package com.finaxis.platform.member.application

import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.REVIEWABLE_STATUSES
import org.springframework.stereotype.Component
import java.util.UUID

/** Which member a check is about to change. */
data class MemberToVerify(
    val memberId: UUID,
    val rowVersion: Long,
)

/** The member a check holds, and whether its own maker is checking, a switch being off. */
data class LockedForVerification(
    val member: MemberRecord,
    val selfApproved: Boolean,
)

/**
 * What a check holds first: the member's row, and the right to check it (ADR 0062 D8).
 *
 * An application is checked while `SUBMITTED`, not by whoever captured or submitted it unless the
 * identity-verification switch is off. A member a legacy import brought in (#549) has no
 * application: they are checked once admitted, and not by whoever uploaded or approved the file
 * unless the import-verification switch, which alone governs that, is off.
 */
@Component
class IdentityVerificationLock(
    private val applications: MemberApplicationLock,
    private val importers: MemberImporterExclusion,
) {
    /**
     * Locks the member row. The authorised combined lookup (ADR 0030 point 6): [visibility],
     * where the caller may verify, is learnt before the row is read.
     */
    fun lock(
        actor: MemberActor,
        visibility: MemberBranchVisibility,
        target: MemberToVerify,
    ): LockedForVerification {
        val member = applications.lock(actor, visibility, target.memberId)
        if (member.importBatchId == null) {
            val selfApproved =
                applications.requireSecondPerson(
                    actor,
                    member,
                    MemberAuditActions.IDENTIFIER_VERIFY,
                    ApplicationDecision.IDENTITY,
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
            return LockedForVerification(member, selfApproved)
        }
        val selfApproved =
            importers.requireNotImporter(actor.actorId, member) {
                deny(actor.actorId, member, MemberErrors.VERIFIER_IS_MAKER)
            }
        applications.requireState(
            member,
            ExpectedState(
                target.rowVersion,
                REVIEWABLE_STATUSES,
                MemberErrors.VERIFICATION_NOT_OPEN,
                "Only an active, dormant or suspended imported member's identity is checked.",
            ),
        )
        return LockedForVerification(member, selfApproved)
    }

    /**
     * Records a refused check of [member], with the [facts] of what was checked; the
     * row survives the caller's rollback.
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
