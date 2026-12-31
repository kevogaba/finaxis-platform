package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.application.LendingApprovalAct
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.LendingDecisions
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Approves waivers (#614, ADR 0069 N10, N14), which takes them off the loan. It joins the posting
 * transaction of its caller and locks the member, the waiver and the loan, in this order (N16).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LoanWaiverApprovalService(
    private val access: LoanWaiverPermissionGuard,
    private val waivers: LoanWaiverStore,
    private val authority: LoanWaiverAuthority,
    private val decisions: LendingDecisions,
    private val postings: LoanWaiverPostings,
    private val auditService: AuditService,
) {
    /** Approves what another person asked for, up to the actor's own limit. */
    fun approve(
        actor: LendingActor,
        waiverId: UUID,
    ): LoanWaiver {
        val seen = access.waiver(actor, waiverId, LendingPermissions.LOAN_WAIVER_APPROVE)
        postings.holdMember(seen)
        val pending = checkNotNull(waivers.find(seen.organisationId, seen.id, forUpdate = true))
        decisions.requirePending(pending)
        val action = LendingAuditActions.LOAN_WAIVER_APPROVE
        val own = decisions.requireApprover(actor, pending, LendingApprovalAct.WAIVER, action)
        authority.requireMayApprove(actor, pending)
        val movement = postings.waive(pending, actor.actorId)
        val outcome = WaiverOutcome(DecisionStatus.APPROVED, actor.actorId, movement.id)
        check(waivers.decide(pending, outcome)) { "The locked pending waiver was not decided." }
        val after = checkNotNull(waivers.find(pending.organisationId, pending.id))
        auditService.record(
            LendingAuditCommands.about(action, actor.actorId, after, selfApproved = own),
        )
        return after
    }
}
