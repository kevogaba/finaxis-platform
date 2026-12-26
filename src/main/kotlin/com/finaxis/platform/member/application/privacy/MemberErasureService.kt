package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberRetentionLookup
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberChangeRecorder
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.DataSubjectOutcome
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.DataSubjectRequestStatus
import com.finaxis.platform.member.domain.ErasureRefusal
import com.finaxis.platform.member.domain.ErasureRule
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Whether the retention rules let a member be erased today. */
@Component
class ErasureEligibility(
    private val retention: MemberRetentionLookup,
    private val deadlines: ResponseDeadline,
) {
    /** The reason to refuse, or null. */
    fun refusal(member: ErasureMember): ErasureRefusal? =
        ErasureRule.refusal(
            member.subject,
            retention.exitedMemberRetentionYears(member.organisationId),
            deadlines.today(member.organisationId),
        )
}

/**
 * Approves a recorded erasure request as a second person (`data_subject_request.approve`): every
 * [MemberDataEraser] pseudonymises what it holds of the member, in one transaction. Financial
 * records are never touched. Nothing erases without a request and an approval.
 */
@Service
class MemberErasureService(
    private val guard: MemberPermissionGuard,
    private val requests: DataSubjectRequestStore,
    private val members: MemberErasureStore,
    private val eligibility: ErasureEligibility,
    private val erasers: List<MemberDataEraser>,
    private val records: ErasureRecords,
) {
    /**
     * Erases the member of the open erasure request [requestId] and completes it; [confirmation]
     * is the member number the approver retypes, or an unnumbered applicant's name. The member's
     * other open requests are closed. Locks requests, then the member.
     */
    @Transactional
    fun approve(
        actor: MemberActor,
        requestId: UUID,
        confirmation: String,
    ): DataSubjectRequest {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.REQUEST_APPROVE,
        )
        val request = openErasure(actor.organisationId, requestId)
        requireSecondPerson(actor.actorId, request)
        val member =
            checkNotNull(members.lock(actor.organisationId, request.memberId)) {
                "A request names a member of its tenant."
            }
        requireErasable(actor.actorId, request, member, confirmation)
        val signingFor = members.signingFor(member.organisationId, member.id)
        erasers.forEach { it.erase(member.organisationId, member.id, actor.actorId) }
        val completed = close(request, DataSubjectOutcome.ERASED, actor.actorId)
        records.erased(actor.actorId, member, completed, signingFor)
        // Skipping one being answered now: its refusal keeps no text for an erased member.
        requests
            .lockOpenOfMember(member.organisationId, member.id, skipLocked = true)
            .forEach {
                records.closed(
                    actor.actorId,
                    close(it, DataSubjectOutcome.NO_ACTION_NEEDED, actor.actorId),
                )
            }
        return completed
    }

    private fun close(
        request: DataSubjectRequest,
        outcome: DataSubjectOutcome,
        actorId: UUID,
    ) = requests.answer(
        request,
        DataSubjectAnswer(DataSubjectRequestStatus.COMPLETED, outcome, null, actorId),
    )

    private fun requireErasable(
        approverId: UUID,
        request: DataSubjectRequest,
        member: ErasureMember,
        confirmation: String,
    ) {
        eligibility.refusal(member)?.let { refusal ->
            val code = "member.erasure_" + refusal.name.lowercase()
            records.denied(approverId, request, code)
            throw ConflictException(code = code, safeDetail = refusal.detail())
        }
        if (!member.confirms(confirmation)) {
            records.denied(approverId, request, MemberErrors.ERASURE_CONFIRMATION_MISMATCH)
            throw InvalidOperationException(
                code = MemberErrors.ERASURE_CONFIRMATION_MISMATCH,
                safeDetail = "The confirmation does not match the member.",
            )
        }
    }

    /** The open erasure request, with every open request of its member locked in id order. */
    private fun openErasure(
        organisationId: UUID,
        requestId: UUID,
    ): DataSubjectRequest {
        val found =
            requests.find(organisationId, requestId) ?: throw ResourceNotFoundException()
        val locked =
            requests.lockOpenOfMember(organisationId, found.memberId, skipLocked = false)
        val request =
            locked.firstOrNull { it.id == requestId }
                ?: checkNotNull(requests.find(organisationId, requestId))
        request.requireOpen()
        if (request.kind != DataSubjectRequestKind.ERASURE) {
            throw ConflictException(
                code = MemberErrors.REQUEST_WRONG_KIND,
                safeDetail = "Only an erasure request is approved.",
            )
        }
        return request
    }

    private fun requireSecondPerson(
        approverId: UUID,
        request: DataSubjectRequest,
    ) {
        if (request.createdBy != approverId) return
        records.denied(approverId, request, MemberErrors.APPROVER_IS_REQUESTER)
        throw ForbiddenOperationException(
            code = MemberErrors.APPROVER_IS_REQUESTER,
            safeDetail = "The person who recorded an erasure request cannot approve it.",
        )
    }

    private fun ErasureRefusal.detail(): String =
        when (this) {
            ErasureRefusal.ALREADY_ERASED -> {
                "The member's personal data is already erased."
            }

            ErasureRefusal.CURRENT_MEMBER -> {
                "A current member cannot be erased."
            }

            ErasureRefusal.APPLICATION_IN_PROGRESS -> {
                "Withdraw or reject the application before erasing."
            }

            ErasureRefusal.RETENTION_NOT_CONFIGURED -> {
                "The organisation has stated no retention period for former members."
            }

            ErasureRefusal.RETENTION_NOT_ELAPSED -> {
                "The retention period for this former member has not passed."
            }
        }
}

/** The audit and change-log rows of an erasure. */
@Component
class ErasureRecords(
    private val auditService: AuditService,
    private val changes: MemberChangeRecorder,
) {
    /** The erasure happened. */
    fun erased(
        approverId: UUID,
        member: ErasureMember,
        request: DataSubjectRequest,
        signingFor: List<SigningFor>,
    ) {
        auditService.record(
            MemberAuditCommands.request(MemberAuditActions.ERASE, approverId, request),
        )
        changes.erased(approverId, member.organisationId, member.id, member.homeBranchId)
        changes.signatoryErased(approverId, member.organisationId, member.id, signingFor)
    }

    /** Another open request of an erased member was closed with it. */
    fun closed(
        approverId: UUID,
        request: DataSubjectRequest,
    ) {
        auditService.record(
            MemberAuditCommands.request(
                MemberAuditActions.REQUEST_COMPLETE,
                approverId,
                request,
            ),
        )
    }

    /** A refused erasure, recorded even though the caller rolls back. */
    fun denied(
        actorId: UUID,
        request: DataSubjectRequest,
        refusalCode: String,
    ) {
        auditService.recordIndependently(
            MemberAuditCommands.request(
                MemberAuditActions.ERASE,
                actorId,
                request,
                refusalCode,
            ),
        )
    }
}
