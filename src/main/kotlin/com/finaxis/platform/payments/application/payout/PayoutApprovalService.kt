package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.PayoutBatchSwitch
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Approves a payout that is paid in cash or by cheque, which no batch does (#578, #580, ADR 0067
 * M11). A teller may then pay it, or a cheque be drawn for it. Another person than the one who
 * released the money approves, unless the tenant switched the second person of payouts off (ADR
 * 0066). Savings in cash are not approved here: the teller's own limit decides (ADR 0068 O8).
 */
@Service
@Transactional
class PayoutApprovalService(
    private val guard: PaymentPermissionGuard,
    private val payouts: PayoutStore,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: PayoutBatchSwitch,
    private val auditService: AuditService,
) {
    /** Approves the payout. Nothing is posted until it is paid or drawn. */
    fun approve(
        actor: PaymentActor,
        payoutId: UUID,
    ): Payout {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.PAYOUT_APPROVE,
            )
        val payout =
            payouts
                .find(actor.organisationId, payoutId, forUpdate = true)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        if (payout.channel !in ALONE || payout.status != PayoutStatus.PENDING) {
            conflict(
                PaymentErrors.PAYOUT_STATE,
                "Only a PENDING payout in cash or by cheque is approved alone.",
            )
        }
        if (payout.tellerDecides && payout.channel == PayoutChannel.CASH) {
            conflict(
                PaymentErrors.PAYOUT_STATE,
                "A teller pays this payout as it is, within their own limit.",
            )
        }
        val self = payout.requestedBy == actor.actorId
        if (self && switches.requiresSecondPerson(actor.organisationId, secondPerson)) {
            denySelfDecision(actor, payout)
        }
        val approved = payouts.markApproved(payout, actor.actorId)
        auditService.record(
            PayoutAuditCommands.approval(actor.actorId, approved, selfApproved = self),
        )
        return approved
    }

    private fun denySelfDecision(
        actor: PaymentActor,
        payout: Payout,
    ): Nothing {
        val code = PaymentErrors.PAYOUT_SELF_DECISION
        auditService.recordIndependently(
            PayoutAuditCommands.approval(actor.actorId, payout, refusalCode = code),
        )
        throw ForbiddenOperationException(
            code = code,
            safeDetail = "The person who released the money may not approve its payout.",
        )
    }

    private companion object {
        /** How a payout is paid that no file pays. */
        val ALONE = setOf(PayoutChannel.CASH, PayoutChannel.CHEQUE)
    }
}
