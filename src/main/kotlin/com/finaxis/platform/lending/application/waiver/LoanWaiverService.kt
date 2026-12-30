package com.finaxis.platform.lending.application.waiver

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.LendingDecisions
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireReason
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanWaiverKind
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** A request to waive [amount] of a loan. */
data class RequestWaiverCommand(
    val loanId: UUID,
    val kind: LoanWaiverKind,
    val amount: BigDecimal,
    val reason: String?,
) {
    override fun toString(): String = "RequestWaiverCommand(kind=$kind)"
}

/**
 * What people ask to waive of loans (#614, ADR 0069 N10). Asking changes nothing on the loan;
 * [LoanWaiverApprovalService] is what does.
 */
@Service
class LoanWaiverService(
    private val access: LoanWaiverPermissionGuard,
    private val waivers: LoanWaiverStore,
    private val waivable: LoanWaivable,
    private val decisions: LendingDecisions,
    private val auditService: AuditService,
) {
    /** Asks to waive part of a running loan. */
    @Transactional
    fun request(
        actor: LendingActor,
        command: RequestWaiverCommand,
    ): LoanWaiver {
        val held =
            access.loan(actor, command.loanId, LendingPermissions.LOAN_WAIVER_REQUEST)
        val terms = WaiverTerms(command.kind, command.amount, requireReason(command.reason))
        if (terms.amount.signum() == 0 || !LoanAmounts.fits(terms.amount, held.loan.currencyCode)) {
            invalid(
                LendingErrors.FIELD_INVALID,
                "The amount is above zero, in the loan's currency.",
                "amount",
            )
        }
        waivable.require(held, terms)
        val waiver =
            try {
                waivers.insert(actor.organisationId, held.loan.id, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                conflict(
                    LendingErrors.PENDING_EXISTS,
                    "A waiver of this kind already waits for the loan.",
                    ex,
                )
            }
        audit(LendingAuditActions.LOAN_WAIVER_REQUEST, actor, waiver)
        return waiver
    }

    /** Rejects what another person asked for, with a reason. */
    @Transactional
    fun reject(
        actor: LendingActor,
        waiverId: UUID,
        reason: String?,
    ): LoanWaiver {
        val pending = lockPending(actor, waiverId, LendingPermissions.LOAN_WAIVER_APPROVE)
        val stated = requireReason(reason)
        val action = LendingAuditActions.LOAN_WAIVER_REJECT
        decisions.requireRejecter(actor, pending, action)
        val outcome = WaiverOutcome(DecisionStatus.REJECTED, actor.actorId, reason = stated)
        return end(actor, pending, outcome, action)
    }

    /** Takes a request back; only whoever made it may. */
    @Transactional
    fun withdraw(
        actor: LendingActor,
        waiverId: UUID,
    ): LoanWaiver {
        val pending = lockPending(actor, waiverId, LendingPermissions.LOAN_WAIVER_REQUEST)
        val action = LendingAuditActions.LOAN_WAIVER_WITHDRAW
        decisions.requireProposer(actor, pending, action)
        return end(actor, pending, WaiverOutcome(DecisionStatus.WITHDRAWN, actor.actorId), action)
    }

    private fun lockPending(
        actor: LendingActor,
        waiverId: UUID,
        permission: String,
    ): LoanWaiver {
        val seen = access.waiver(actor, waiverId, permission)
        val held = checkNotNull(waivers.find(seen.organisationId, seen.id, forUpdate = true))
        decisions.requirePending(held)
        return held
    }

    private fun end(
        actor: LendingActor,
        waiver: LoanWaiver,
        outcome: WaiverOutcome,
        action: String,
    ): LoanWaiver {
        check(waivers.decide(waiver, outcome)) { "The locked pending waiver was not decided." }
        val after = checkNotNull(waivers.find(waiver.organisationId, waiver.id))
        audit(action, actor, after)
        return after
    }

    private fun audit(
        action: String,
        actor: LendingActor,
        waiver: LoanWaiver,
    ) = auditService.record(LendingAuditCommands.about(action, actor.actorId, waiver))
}
