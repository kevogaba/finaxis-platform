package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.domain.MemberAuditActions
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Writes one accepted check: the evidence, the identifier's state, the member's version, the audit
 * row and the change log, in the caller's transaction. A check an importer makes of their own
 * import, with the switch off, is audited `HIGH` (ADR 0066).
 */
@Component
class IdentityVerificationRecorder(
    private val verifications: IdentityVerificationStore,
    private val identifiers: MemberIdentifierStore,
    private val members: MemberStore,
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** Records [verification] of the locked [member]'s [identifier] and returns the member. */
    fun record(
        member: MemberRecord,
        identifier: StoredIdentifierIndex,
        verification: NewIdentityVerification,
        changeLog: MemberChangeRecorder = changes,
        selfApproved: Boolean = false,
    ): MemberRecord {
        val actorId: UUID = verification.verifiedBy
        val outcome = verification.evidence.outcome
        verifications.append(verification)
        identifiers.setVerificationStatus(
            member.organisationId,
            identifier.id,
            outcome.status,
            actorId,
        )
        val after = members.touch(member, actorId)
        val selfApproval: Map<String, Any> =
            if (selfApproved) mapOf(MemberAuditCommands.SELF_APPROVED to true) else emptyMap()
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.IDENTIFIER_VERIFY,
                actorId,
                after,
                identifierAuditFacts(identifier) +
                    selfApproval +
                    mapOf(
                        MemberAuditCommands.VERIFICATION_SOURCE to verification.source.name,
                        MemberAuditCommands.VERIFICATION_OUTCOME to outcome.name,
                    ),
            ),
        )
        changeLog.identifierVerified(actorId, after, identifier, outcome.status)
        return after
    }
}
