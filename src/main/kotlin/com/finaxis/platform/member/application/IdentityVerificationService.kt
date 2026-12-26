package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.member.domain.VerificationStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * One check of a member identifier against the document an officer holds. [documentNumber] is
 * what they typed from it; the string form is redacted.
 */
data class VerifyIdentifierCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val identifierId: UUID,
    val rowVersion: Long,
    val outcome: VerificationOutcome,
    val documentSeen: DocumentSeen,
    val documentNumber: String?,
) {
    override fun toString(): String =
        "VerifyIdentifierCommand(identifierId=$identifierId, outcome=$outcome, [redacted])"
}

/**
 * Records the check of a member's identifier (ADR 0062 D8), under the member row lock, with
 * `member_identity.verify` at the home branch: of a `SUBMITTED` application, or of an admitted
 * imported member (#549), whose already verified numbers are not checked again. `VERIFIED` needs
 * the number typed from the document to match the stored one, compared by blind index so that
 * nothing stored is opened; no refusal, audit row or log line holds the number.
 */
@Service
class IdentityVerificationService(
    private val guard: MemberPermissionGuard,
    private val lock: IdentityVerificationLock,
    private val identifiers: MemberIdentifierStore,
    private val rules: MemberIdentifierRules,
    private val sources: IdentitySources,
    private val recorder: IdentityVerificationRecorder,
) {
    /** Appends the evidence, sets the identifier's state and returns the member's new version. */
    @Transactional
    fun verify(command: VerifyIdentifierCommand): MemberRecord {
        val actorId = command.actor.actorId
        val visibility =
            guard.mutationBranchVisibility(
                actorId,
                command.actor.organisationId,
                MemberPermissions.IDENTITY_VERIFY,
            )
        val locked =
            lock.lock(
                command.actor,
                visibility,
                MemberToVerify(command.memberId, command.rowVersion),
            )
        val member = locked.member
        val identifier =
            identifiers
                .currentIndexes(member.organisationId, member.id)
                .firstOrNull { it.id == command.identifierId }
                ?: throw ResourceNotFoundException()
        if (!identifier.type.verifiable) {
            throw InvalidOperationException(
                code = MemberErrors.IDENTIFIER_NOT_VERIFIABLE,
                safeDetail = "A phone number or an email address has no document to check.",
            )
        }
        requireOpenToCheck(member, identifier)
        requireProvingDocument(command, identifier)
        if (command.outcome == VerificationOutcome.VERIFIED) {
            requireMatch(command, member, identifier)
        }
        val source = sources.select(member.organisationId)
        val evidence =
            source.adapter.check(IdentityAttestation(command.outcome, command.documentSeen))
        return recorder.record(
            member,
            identifier,
            NewIdentityVerification(
                organisationId = member.organisationId,
                identifierId = identifier.id,
                source = source.adapter.source,
                evidence = evidence,
                fallbackReason = source.fallback,
                verifiedBy = actorId,
            ),
            selfApproved = locked.selfApproved,
        )
    }

    private fun requireOpenToCheck(
        member: MemberRecord,
        identifier: StoredIdentifierIndex,
    ) {
        if (member.importBatchId != null &&
            identifier.verificationStatus == VerificationStatus.VERIFIED
        ) {
            throw ConflictException(
                code = MemberErrors.IDENTIFIER_ALREADY_VERIFIED,
                safeDetail = "This number is already verified.",
            )
        }
    }

    private fun requireProvingDocument(
        command: VerifyIdentifierCommand,
        identifier: StoredIdentifierIndex,
    ) {
        val proving = identifier.type.provingDocument ?: return
        if (command.documentSeen != proving) {
            throw InvalidOperationException(
                code = MemberErrors.DOCUMENT_NOT_MATCHING,
                safeDetail = "This identifier is checked against a $proving only.",
            )
        }
    }

    private fun requireMatch(
        command: VerifyIdentifierCommand,
        member: MemberRecord,
        identifier: StoredIdentifierIndex,
    ) {
        val typed =
            command.documentNumber
                ?: throw InvalidOperationException(
                    code = MemberErrors.DOCUMENT_NUMBER_REQUIRED,
                    safeDetail = "Type the number from the document to verify it.",
                )
        val index = rules.searchIndex(member.organisationId, identifier.type, typed)
        if (index != null && index.contentEquals(identifier.blindIndex)) return
        lock.deny(
            command.actor.actorId,
            member,
            MemberErrors.IDENTIFIER_MISMATCH,
            identifierAuditFacts(identifier),
        )
        throw InvalidOperationException(
            code = MemberErrors.IDENTIFIER_MISMATCH,
            safeDetail = "The number typed is not the one recorded for the member.",
        )
    }
}
