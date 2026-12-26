package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** Which states an act accepts, and how it refuses the others. */
data class ExpectedState(
    val rowVersion: Long,
    val statuses: Set<MemberStatus>,
    val code: String,
    val detail: String,
)

/**
 * What every act on a submitted application holds first: the member row, the right not to have
 * made it, and its state (ADR 0062 W2).
 */
@Component
class MemberApplicationLock(
    private val members: MemberStore,
    private val verifications: IdentityVerificationStore,
    private val auditService: AuditService,
    private val secondPerson: ApplicationSecondPerson,
) {
    /**
     * Locks the member row. The authorised combined lookup (ADR 0030 point 6): [visibility],
     * where the caller may act, is learnt before the row is read, so an unknown id and a member
     * of another branch are refused alike.
     */
    fun lock(
        actor: MemberActor,
        visibility: MemberBranchVisibility,
        memberId: UUID,
    ): MemberRecord {
        // Both codes are held somewhere, or the guard refused; no branch holds the two.
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return members.lock(actor.organisationId, memberId, visibility.restriction)
            ?: throw unseenMember(visibility)
    }

    /**
     * False for a second person. Whoever captured or ever submitted the application is refused
     * unless the tenant's switch of [decision] is off, recording a `DENIED` [action] row that
     * outlives the rollback; with it off, true: a self-approval, audited `HIGH` by the caller.
     * Call inside the act's write transaction.
     */
    fun requireSecondPerson(
        actor: MemberActor,
        member: MemberRecord,
        action: String,
        decision: ApplicationDecision,
    ): Boolean {
        val ownApplication =
            member.createdBy == actor.actorId ||
                verifications.hasSubmitted(actor.organisationId, member.id, actor.actorId)
        if (!ownApplication) return false
        if (!secondPerson.requiredBy(actor.organisationId, decision)) return true
        deny(action, actor.actorId, member, decision.refusalCode)
        throw ForbiddenOperationException(
            code = decision.refusalCode,
            safeDetail = "Whoever captured or submitted the application cannot decide on it.",
        )
    }

    /** Refuses an erased member, then a state or version the act does not accept. */
    fun requireState(
        member: MemberRecord,
        expected: ExpectedState,
    ) {
        member.requireNotErased()
        if (member.status !in expected.statuses) {
            throw ConflictException(code = expected.code, safeDetail = expected.detail)
        }
        if (member.rowVersion != expected.rowVersion) {
            throw ConflictException(
                code = MemberErrors.STALE,
                safeDetail = "The member changed since it was read.",
            )
        }
    }

    /** A refused act, recorded in a transaction of its own. */
    fun deny(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        code: String,
        facts: Map<String, Any> = emptyMap(),
    ) {
        auditService.recordIndependently(
            MemberAuditCommands.denied(action, actorId, member, code, facts),
        )
    }
}
