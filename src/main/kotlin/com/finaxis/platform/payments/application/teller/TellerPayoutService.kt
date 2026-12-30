package com.finaxis.platform.payments.application.teller

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutIssue
import com.finaxis.platform.payments.application.payout.PayoutStore
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.receipt.ReceiptEntry
import com.finaxis.platform.payments.application.receipt.ReceiptFact
import com.finaxis.platform.payments.application.receipt.ReceiptPosting
import com.finaxis.platform.payments.application.till.HeldTill
import com.finaxis.platform.payments.application.till.NewTillMovement
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.PayoutStatus
import com.finaxis.platform.payments.domain.TellerOperation
import com.finaxis.platform.payments.domain.TillMovementType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The payouts a teller may see and pay (#578). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TellerPayouts(
    private val guard: PaymentPermissionGuard,
    private val payouts: PayoutStore,
) {
    /** The payout, unlocked, at a branch where [actor] reads payouts. */
    fun find(
        actor: PaymentActor,
        payoutId: UUID,
    ): Payout {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.PAYOUT_VIEW,
            )
        return payouts
            .find(actor.organisationId, payoutId)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** Requires a payout that waits to be paid in cash. */
    fun requirePayable(payout: Payout) {
        val ready =
            payout.status == PayoutStatus.APPROVED ||
                (payout.tellerDecides && payout.status == PayoutStatus.PENDING)
        if (payout.channel != PayoutChannel.CASH || !ready) {
            conflict(PaymentErrors.PAYOUT_STATE, "The payout is not approved to be paid in cash.")
        }
    }
}

/**
 * Pays an approved payout in cash at the caller's open session (#578, ADR 0067 M4, M11), or one of
 * savings that needs no approval of its own (ADR 0068 O8). It has reached the member once it is
 * posted, so nothing confirms it later.
 *
 * Locks: the member, the session, the till, the payout, the business date, the approval.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
class TellerPayoutService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val sessions: TellerSessions,
    private val payable: TellerPayouts,
    private val authority: TellerAuthority,
    private val posting: ReceiptPosting,
    private val cash: TillCash,
    private val payouts: PayoutStore,
    private val auditService: AuditService,
) {
    /** Pays it. A repeat at the same session answers with the payout and pays nothing. */
    fun pay(
        actor: PaymentActor,
        sessionId: UUID,
        payoutId: UUID,
        approvalId: UUID?,
    ): Payout {
        val operates =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.SESSION_OPERATE,
            )
        val seen = sessions.find(actor, sessionId, operates)
        val found = payable.find(actor, payoutId)
        authority.requireKnown(actor.organisationId, approvalId)
        checks.holdMember(actor, found.memberId)
        val held = sessions.lockOwn(actor, seen)
        val payout = lock(found)
        if (payout.issue?.tillSessionId == sessionId) return payout
        payable.requirePayable(payout)
        sessions.requireServing(held, checks.openDay(actor.organisationId))
        if (held.till.cashBalance < payout.amount) {
            conflict(PaymentErrors.CASH_INSUFFICIENT, "The till holds less than the payout.")
        }
        val approval = authority.require(actor, held, payout.asAct(), approvalId)
        val paid = post(payout, held, actor.actorId)
        approval?.let { authority.use(it, held, receiptId = null, actor.actorId) }
        auditService.record(
            PayoutAuditCommands.payout(PaymentAuditActions.PAYOUT_PAY_CASH, actor.actorId, paid),
        )
        return paid
    }

    private fun lock(found: Payout): Payout =
        checkNotNull(payouts.find(found.organisationId, found.id, forUpdate = true)) {
            "A payout is never deleted."
        }

    private fun post(
        payout: Payout,
        held: HeldTill,
        actorId: UUID,
    ): Payout {
        val till = held.till
        val key = "payout:${payout.id}"
        val journal =
            actingFor(till.organisationId, actorId, till.branchId) {
                posting.post(
                    ReceiptEntry(
                        organisationId = till.organisationId,
                        actorId = actorId,
                        branchId = till.branchId,
                        event = PaymentPostingEvent.CASH_PAID,
                        mappingSetId = posting.tenantSet(till.organisationId),
                        sourceId = payout.id,
                        key = key,
                        amount = payout.amount,
                        currencyCode = payout.currencyCode,
                        facts =
                            listOf(
                                ReceiptFact(CLEARED_FACT, payout.branchId, payout.number),
                                ReceiptFact(TillCash.CASH_OUT_FACT, till.branchId, till.code),
                            ),
                        narrative = "Payout ${payout.number}, cash at ${till.code}",
                    ),
                )
            }.journals.single { it.branchId == till.branchId }.journalEntryId
        cash.record(
            held,
            NewTillMovement(
                type = TillMovementType.PAYOUT,
                amount = payout.amount.negate(),
                businessDate = held.session.businessDate,
                sourceReference = key,
                journalEntryId = journal,
            ),
            actorId,
        )
        val issue = PayoutIssue(journal, settlementAccountId = null, held.session.id)
        val approved =
            if (payout.status == PayoutStatus.PENDING) {
                payouts.markApproved(payout, actorId)
            } else {
                payout
            }
        return payouts.markConfirmed(payouts.markIssued(approved, issue, actorId), null, actorId)
    }

    private companion object {
        const val CLEARED_FACT = "PAYOUT_CLEARED"
    }
}

/** What paying the payout at a till is. */
internal fun Payout.asAct() =
    TellerAct(
        TellerOperation.PAYOUT,
        memberId,
        id,
        amount,
        currencyCode,
        limitRequired = tellerDecides,
    )
