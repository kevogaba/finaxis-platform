package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.DataSubjectOutcome
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.DataSubjectRequestStatus
import com.finaxis.platform.member.domain.ERASED_TEXT
import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** A request to record. [dueOn] is stated only where the pack states no response period. */
data class OpenDataSubjectRequestCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val kind: DataSubjectRequestKind,
    val receivedOn: LocalDate?,
    val dueOn: LocalDate?,
)

/** A refusal of an open request. The reason is personal text and never printed or audited. */
data class RefuseDataSubjectRequestCommand(
    val actor: MemberActor,
    val requestId: UUID,
    val reason: String,
) {
    override fun toString(): String = "RefuseDataSubjectRequestCommand(requestId=$requestId)"
}

/**
 * Records and answers data-subject requests under `data_subject_request.manage`, tenant-wide: the
 * data protection officer acts for the whole society. Erasure is [MemberErasureService]'s.
 */
@Service
class DataSubjectRequestService(
    private val guard: MemberPermissionGuard,
    private val requests: DataSubjectRequestStore,
    private val members: MemberErasureStore,
    private val recorder: DataSubjectRequestRecorder,
    private val deadlines: ResponseDeadline,
    private val auditService: AuditService,
) {
    /** Records a request of a member or former applicant. */
    @Transactional
    fun open(command: OpenDataSubjectRequestCommand): DataSubjectRequest {
        val actor = command.actor
        require(actor)
        if (command.kind == DataSubjectRequestKind.CONSENT_WITHDRAWAL) {
            refuseInvalid(
                MemberErrors.REQUEST_KIND_NOT_ALLOWED,
                "A withdrawal is recorded as a consent.",
            )
        }
        val member =
            members.lock(actor.organisationId, command.memberId)
                ?: throw ResourceNotFoundException()
        if (member.subject.erased) {
            throw ConflictException(
                code = MemberErrors.ERASED,
                safeDetail = "The member's personal data has been erased.",
            )
        }
        val today = deadlines.today(actor.organisationId)
        val receivedOn = command.receivedOn ?: today
        if (receivedOn.isAfter(today) || receivedOn.year < 1) {
            refuseInvalid(
                MemberErrors.RECEIVED_ON_INVALID,
                "The receipt date is after the business date.",
            )
        }
        return recorder.record(
            NewDataSubjectRequest(
                actor.organisationId,
                member.id,
                command.kind,
                receivedOn,
                dueOn(command, receivedOn),
                actor.actorId,
            ),
        )
    }

    /** Answers an open request that is not an erasure. */
    @Transactional
    fun complete(
        actor: MemberActor,
        requestId: UUID,
        outcome: DataSubjectOutcome,
    ): DataSubjectRequest {
        require(actor)
        val request = lockOpen(actor, requestId)
        if (request.kind == DataSubjectRequestKind.ERASURE ||
            outcome == DataSubjectOutcome.ERASED
        ) {
            throw ConflictException(
                code = MemberErrors.REQUEST_WRONG_KIND,
                safeDetail = "An erasure is answered by a second person's approval or a refusal.",
            )
        }
        return answer(
            request,
            DataSubjectAnswer(DataSubjectRequestStatus.COMPLETED, outcome, null, actor.actorId),
            MemberAuditActions.REQUEST_COMPLETE,
        )
    }

    /**
     * Refuses an open request, keeping the reason on the request alone, and none of it for a
     * member who has been erased.
     */
    @Transactional
    fun refuse(command: RefuseDataSubjectRequestCommand): DataSubjectRequest {
        val actor = command.actor
        require(actor)
        val reason = FreeText.trim(command.reason)
        if (reason.isEmpty() || reason.codePointCount(0, reason.length) > MAX_REASON) {
            refuseInvalid(
                MemberErrors.REFUSAL_REASON_INVALID,
                "A refusal states a reason of 1 to $MAX_REASON characters.",
            )
        }
        // The request first, then the member: the order an erasure takes them in.
        val request = lockOpen(actor, command.requestId)
        val member = members.lock(actor.organisationId, request.memberId)
        val kept = if (member?.subject?.erased == true) ERASED_TEXT else reason
        return answer(
            request,
            DataSubjectAnswer(DataSubjectRequestStatus.REFUSED, null, kept, actor.actorId),
            MemberAuditActions.REQUEST_REFUSE,
        )
    }

    private fun require(actor: MemberActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.REQUEST_MANAGE,
        )

    private fun dueOn(
        command: OpenDataSubjectRequestCommand,
        receivedOn: LocalDate,
    ): LocalDate {
        val stated = command.dueOn
        val fromPack = deadlines.dueOn(command.actor.organisationId, receivedOn)
        if (fromPack != null && stated != null && stated != fromPack) {
            refuseInvalid(
                MemberErrors.DUE_DATE_SET_BY_PACK,
                "The regulatory pack sets the due date.",
            )
        }
        val dueOn =
            fromPack
                ?: stated
                ?: refuseInvalid(
                    MemberErrors.DUE_DATE_REQUIRED,
                    "State the due date: the regulatory pack states no response period.",
                )
        if (dueOn.isBefore(receivedOn) || dueOn.year > MAX_YEAR) {
            refuseInvalid(MemberErrors.DUE_DATE_INVALID, "The due date is before the receipt.")
        }
        return dueOn
    }

    private fun lockOpen(
        actor: MemberActor,
        requestId: UUID,
    ): DataSubjectRequest {
        val request =
            requests.lock(actor.organisationId, requestId) ?: throw ResourceNotFoundException()
        request.requireOpen()
        return request
    }

    private fun answer(
        request: DataSubjectRequest,
        answer: DataSubjectAnswer,
        action: String,
    ): DataSubjectRequest {
        val answered = requests.answer(request, answer)
        auditService.record(MemberAuditCommands.request(action, answer.actorId, answered))
        return answered
    }

    private fun refuseInvalid(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

    private companion object {
        const val MAX_REASON = 500
        const val MAX_YEAR = 9999
    }
}

/** Refuses a request that has been answered. */
internal fun DataSubjectRequest.requireOpen() {
    if (status != DataSubjectRequestStatus.OPEN) {
        throw ConflictException(
            code = MemberErrors.REQUEST_NOT_OPEN,
            safeDetail = "The request has been answered.",
        )
    }
}
