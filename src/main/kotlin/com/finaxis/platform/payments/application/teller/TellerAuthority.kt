package com.finaxis.platform.payments.application.teller

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.TellerAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.TellerApprovalStatus
import com.finaxis.platform.payments.domain.TellerOperation
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Judges cash against the limits of the people who handle it (ADR 0067 M11). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TellerAuthority(
    private val limits: AuthorityLimits,
    private val approvals: TellerApprovalStore,
    private val auditService: AuditService,
) {
    /**
     * Whether [act] at the till is above the limit of [actorId]. An act that requires a limit is
     * also above that of a person who has none.
     */
    fun isOver(
        actorId: UUID,
        held: HeldTill,
        act: TellerAct,
    ): Boolean {
        val outcome =
            limits.check(
                AuthorityLimitQuery(
                    organisationId = held.till.organisationId,
                    actorId = actorId,
                    branchId = held.till.branchId,
                    operationClass = act.operation.limitClass(),
                    amount = act.amount,
                    currencyCode = act.currencyCode,
                ),
            )
        return outcome == AuthorityLimitOutcome.OVER ||
            (act.limitRequired && outcome == AuthorityLimitOutcome.NONE_CONFIGURED)
    }

    /** Requires [approvalId], when it is given, to be one of the tenant's own. */
    fun requireKnown(
        organisationId: UUID,
        approvalId: UUID?,
    ) {
        if (approvalId != null && approvals.find(organisationId, approvalId) == null) {
            invalid(PaymentErrors.TELLER_APPROVAL_UNKNOWN, "No approval has this id.")
        }
    }

    /**
     * Requires that [actor] may do [act] at the locked till: within their own limit, or as
     * [approvalId] allows. The approval, locked, is returned for [use]. A refusal is recorded
     * `DENIED` in its own transaction.
     */
    fun require(
        actor: PaymentActor,
        held: HeldTill,
        act: TellerAct,
        approvalId: UUID?,
    ): TellerApproval? {
        if (approvalId != null) return usable(held, act, approvalId)
        if (!isOver(actor.actorId, held, act)) return null
        auditService.recordIndependently(
            TellerAuditCommands.refused(
                actorId = actor.actorId,
                held = held,
                act = act,
                refusalCode = PaymentErrors.AUTHORITY_LIMIT,
            ),
        )
        throw ForbiddenOperationException(
            code = PaymentErrors.AUTHORITY_LIMIT,
            safeDetail =
                if (act.limitRequired) {
                    "The amount is above your authority limit for this act, or you have none."
                } else {
                    "The amount is above your authority limit for this act."
                },
        )
    }

    /** Uses [approval] up, for the receipt [receiptId] when it allowed one. */
    fun use(
        approval: TellerApproval,
        held: HeldTill,
        receiptId: UUID?,
        actorId: UUID,
    ) {
        val used = approvals.use(approval, receiptId, actorId)
        auditService.record(
            TellerAuditCommands.approval(PaymentAuditActions.TELLER_USE, actorId, held.till, used),
        )
    }

    private fun usable(
        held: HeldTill,
        act: TellerAct,
        approvalId: UUID,
    ): TellerApproval =
        approvals
            .find(held.till.organisationId, approvalId, forUpdate = true)
            ?.takeIf {
                it.status == TellerApprovalStatus.APPROVED &&
                    it.tillSessionId == held.session.id &&
                    it.act.covers(act)
            } ?: conflict(
            PaymentErrors.TELLER_APPROVAL_UNUSABLE,
            "No approval that is still good allows exactly this at this session.",
        )

    private fun TellerAct.covers(other: TellerAct): Boolean =
        operation == other.operation &&
            memberId == other.memberId &&
            payoutId == other.payoutId &&
            amount.compareTo(other.amount) == 0

    private fun TellerOperation.limitClass(): AuthorityOperationClass =
        when (this) {
            TellerOperation.RECEIPT -> AuthorityOperationClass.TELLER_RECEIPT
            TellerOperation.PAYOUT -> AuthorityOperationClass.TELLER_PAYOUT
        }
}
