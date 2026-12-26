package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.imports.MemberImportStore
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

/** The member a check holds, and whether an importer is checking their own import. */
data class LockedForVerification(
    val member: MemberRecord,
    val selfApproved: Boolean,
)

/**
 * What a check holds first: the member's row, and the right to check it (ADR 0062 D8).
 *
 * An application is checked while `SUBMITTED`, never by whoever captured or submitted it. A member
 * a legacy import brought in (#549) has no application: they are checked once admitted, and never
 * by whoever uploaded or approved the file, unless the tenant's switch is off.
 */
@Component
class IdentityVerificationLock(
    private val applications: MemberApplicationLock,
    private val batches: MemberImportStore,
    private val secondPerson: MemberImportVerificationSecondPerson,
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
        val batchId = member.importBatchId
        if (batchId == null) {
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
            return LockedForVerification(member, selfApproved = false)
        }
        val selfApproved = requireNotImporter(actor, member, batchId)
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

    /** Whether the actor checks their own import, which only a switched-off tenant allows. */
    private fun requireNotImporter(
        actor: MemberActor,
        member: MemberRecord,
        batchId: UUID,
    ): Boolean {
        val batch = checkNotNull(batches.find(member.organisationId, batchId))
        if (actor.actorId != batch.proposedBy && actor.actorId != batch.decidedBy) return false
        if (!secondPerson.requiredBy(member.organisationId)) return true
        deny(actor.actorId, member, MemberErrors.VERIFIER_IS_MAKER)
        throw ForbiddenOperationException(
            code = MemberErrors.VERIFIER_IS_MAKER,
            safeDetail = "Whoever uploaded or approved the import cannot verify its members.",
        )
    }
}
