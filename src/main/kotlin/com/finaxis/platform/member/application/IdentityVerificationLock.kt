package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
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
    private val members: MemberStore,
    private val verifications: IdentityVerificationStore,
    private val auditService: AuditService,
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
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.lock(actor.organisationId, target.memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        requireSecondPerson(actor, member)
        requireCurrentSubmission(member, target.rowVersion)
        return member
    }

    private fun requireCurrentSubmission(
        member: MemberRecord,
        rowVersion: Long,
    ) {
        if (member.status != MemberStatus.SUBMITTED) {
            throw ConflictException(
                code = MemberErrors.NOT_SUBMITTED,
                safeDetail = "Only a submitted member's identity is checked.",
            )
        }
        if (member.rowVersion != rowVersion) {
            throw ConflictException(
                code = MemberErrors.STALE,
                safeDetail = "The member changed since it was read.",
            )
        }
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
        auditService.recordIndependently(
            MemberAuditCommands.denied(
                MemberAuditActions.IDENTIFIER_VERIFY,
                actorId,
                member,
                code,
                facts,
            ),
        )
    }

    private fun requireSecondPerson(
        actor: MemberActor,
        member: MemberRecord,
    ) {
        val ownApplication =
            member.createdBy == actor.actorId ||
                verifications.hasSubmitted(actor.organisationId, member.id, actor.actorId)
        if (!ownApplication) return
        deny(actor.actorId, member, MemberErrors.VERIFIER_IS_MAKER)
        throw ForbiddenOperationException(
            code = MemberErrors.VERIFIER_IS_MAKER,
            safeDetail = "Whoever captured or submitted the application cannot verify it.",
        )
    }
}
