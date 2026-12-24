package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.MemberAuditActions
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Inserts a request with its audit row, in the caller's transaction. */
@Component
class DataSubjectRequestRecorder(
    private val requests: DataSubjectRequestStore,
    private val deadlines: ResponseDeadline,
    private val auditService: AuditService,
) {
    /** Records [request] as `OPEN`. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(request: NewDataSubjectRequest): DataSubjectRequest {
        val opened = requests.insert(request)
        auditService.record(
            MemberAuditCommands.request(
                MemberAuditActions.REQUEST_OPEN,
                request.createdBy,
                opened,
            ),
        )
        return opened
    }

    /**
     * Opens the data protection officer's case for a withdrawn consent, dated by
     * [ResponseDeadline.forWithdrawal].
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun recordWithdrawal(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ): DataSubjectRequest {
        val dates = deadlines.forWithdrawal(organisationId)
        return record(
            NewDataSubjectRequest(
                organisationId,
                memberId,
                DataSubjectRequestKind.CONSENT_WITHDRAWAL,
                dates.receivedOn,
                dates.dueOn,
                actorId,
            ),
        )
    }
}
