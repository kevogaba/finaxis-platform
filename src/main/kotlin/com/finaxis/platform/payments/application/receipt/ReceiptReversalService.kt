package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.ReceiptAuditCommands
import com.finaxis.platform.payments.application.ReceiptReversalSwitch
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.checkoff.CheckoffRemittanceStore
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.application.suspense.SuspenseItem
import com.finaxis.platform.payments.application.suspense.SuspenseItemStore
import com.finaxis.platform.payments.application.suspense.SuspenseKeeping
import com.finaxis.platform.payments.application.suspense.SuspenseResolutionStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.ReceiptReversalOutcome
import com.finaxis.platform.payments.domain.ReceiptReversalStatus
import com.finaxis.platform.payments.domain.ReceiptStatus
import com.finaxis.platform.payments.domain.SuspenseStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Asks for a receipt to be undone, and decides it (#573, ADR 0067 M7). Another person approves,
 * unless the tenant switched that off (ADR 0066); the ledger refuses whoever recorded the receipt
 * in either case. When a statement proves that the money came, only what it paid is undone, and it
 * waits in suspense to be identified again (#577).
 *
 * Every act is authorised at the receipt's branch and joins the route's posting transaction.
 *
 * Locks: the member, for cash the session and the till, the receipt, the item
 * in suspense, the request, the business date, then what each product locks.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of four acts; each is used directly.
class ReceiptReversalService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val receipts: ReceiptStore,
    private val reversals: ReceiptReversalStore,
    private val undoing: ReceiptUndoing,
    private val cash: ReceiptCash,
    private val suspense: SuspenseKeeping,
    private val items: SuspenseItemStore,
    private val resolutions: SuspenseResolutionStore,
    private val remittances: CheckoffRemittanceStore,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: ReceiptReversalSwitch,
    private val auditService: AuditService,
) {
    /** Asks, with a reason, for a receipt to be undone. */
    fun request(
        actor: PaymentActor,
        receiptId: UUID,
        reason: String?,
    ): ReceiptReversal {
        val receipt = lock(actor, receiptId, PaymentPermissions.RECEIPT_REVERSAL_REQUEST)
        val stated = requirePaymentReason(reason)
        requireUndoable(receipt)
        cash.requireInSession(receipt)
        if (reversals.isWaitingFor(receipt)) {
            conflict(PaymentErrors.REVERSAL_WAITING, "Undoing this receipt already waits.")
        }
        val pending = reversals.insert(receipt, stated, actor.actorId)
        audit(PaymentAuditActions.RECEIPT_REVERSAL_REQUEST, actor, receipt, pending)
        return pending
    }

    /** Approves a request, which undoes the receipt and everything it paid. */
    fun approve(
        actor: PaymentActor,
        reversalId: UUID,
    ): ReceiptReversal {
        val act = PaymentAuditActions.RECEIPT_REVERSAL_APPROVE
        val (receipt, pending) =
            lockPending(actor, reversalId, PaymentPermissions.RECEIPT_REVERSAL_APPROVE)
        if (pending.requestedBy == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            denySelfDecision(act, actor, receipt, pending)
        }
        requireUndoable(receipt)
        val today = checks.openDay(actor.organisationId)
        cash.requireInSession(receipt, today)
        val outcome =
            if (receipts.isMatched(receipt)) {
                ReceiptReversalOutcome.TO_SUSPENSE
            } else {
                ReceiptReversalOutcome.REVERSED
            }
        val undone =
            actingFor(actor.organisationId, actor.actorId, receipt.branchId) {
                undoing.giveBackParts(receipt, pending.requestReason, actor.actorId)
                if (outcome == ReceiptReversalOutcome.TO_SUSPENSE) {
                    suspense.open(receipt, today, actor.actorId)
                    receipts.toSuspense(receipt, actor.actorId)
                } else {
                    openItemOf(receipt)?.let { suspense.undo(it, receipt, today, actor.actorId) }
                    undoing.undoMoney(receipt, actor.actorId)
                }
            }
        val approved =
            reversals.decide(
                pending,
                ReceiptReversalStatus.APPROVED,
                outcome,
                null,
                actor.actorId,
            )
        audit(act, actor, undone, approved)
        return approved
    }

    /** Rejects a request with a reason; never the person who asked, who withdraws. */
    fun reject(
        actor: PaymentActor,
        reversalId: UUID,
        reason: String?,
    ): ReceiptReversal {
        val act = PaymentAuditActions.RECEIPT_REVERSAL_REJECT
        val (receipt, pending) =
            lockPending(actor, reversalId, PaymentPermissions.RECEIPT_REVERSAL_APPROVE)
        val stated = requirePaymentReason(reason)
        if (pending.requestedBy == actor.actorId) denySelfDecision(act, actor, receipt, pending)
        val rejected =
            reversals.decide(
                pending,
                ReceiptReversalStatus.REJECTED,
                null,
                stated,
                actor.actorId,
            )
        audit(act, actor, receipt, rejected)
        return rejected
    }

    /** Takes a request back for the person who asked. */
    fun withdraw(
        actor: PaymentActor,
        reversalId: UUID,
    ): ReceiptReversal {
        val act = PaymentAuditActions.RECEIPT_REVERSAL_WITHDRAW
        val (receipt, pending) =
            lockPending(actor, reversalId, PaymentPermissions.RECEIPT_REVERSAL_REQUEST)
        if (pending.requestedBy != actor.actorId) {
            deny(
                act,
                actor,
                receipt,
                pending,
                PaymentErrors.REVERSAL_NOT_REQUESTER to
                    "Only the person who asked may withdraw this request.",
            )
        }
        val withdrawn =
            reversals.decide(
                pending,
                ReceiptReversalStatus.WITHDRAWN,
                null,
                null,
                actor.actorId,
            )
        audit(act, actor, receipt, withdrawn)
        return withdrawn
    }

    private fun requireUndoable(receipt: Receipt) {
        when (receipt.status) {
            ReceiptStatus.ALLOCATED -> {}

            ReceiptStatus.IN_SUSPENSE -> {
                requireMistake(receipt)
            }

            ReceiptStatus.SPLIT -> {
                requireUnexplained(receipt)
            }

            else -> {
                conflict(PaymentErrors.RECEIPT_STATE, "This receipt cannot be undone.")
            }
        }
    }

    /** Once members are credited from an employer's payment, each of them is undone instead. */
    private fun requireUnexplained(receipt: Receipt) {
        if (remittances.isExplained(receipt)) {
            conflict(
                PaymentErrors.REMITTANCE_RECEIPT_USED,
                "A remittance says what this payment is for.",
            )
        }
    }

    /** Money in suspense that did come is identified or refunded, never undone. */
    private fun requireMistake(receipt: Receipt) {
        if (receipts.isMatched(receipt)) {
            conflict(
                PaymentErrors.RECEIPT_MATCHED,
                "A statement shows that this money came; it is identified or refunded instead.",
            )
        }
        if (openItemOf(receipt)?.let(resolutions::isWaitingFor) == true) {
            conflict(PaymentErrors.SUSPENSE_WAITING, "Settling this money waits for a decision.")
        }
    }

    private fun openItemOf(receipt: Receipt): SuspenseItem? =
        items.of(receipt).lastOrNull { it.status == SuspenseStatus.OPEN }

    private fun lockPending(
        actor: PaymentActor,
        reversalId: UUID,
        permission: String,
    ): Pair<Receipt, ReceiptReversal> {
        val visibility = visibility(actor, permission)
        val seen = reversals.find(actor.organisationId, reversalId) ?: throw unseen(visibility)
        val receipt = lock(actor, seen.receiptId, permission)
        val reversal =
            checkNotNull(reversals.find(actor.organisationId, reversalId, forUpdate = true))
        if (reversal.status != ReceiptReversalStatus.PENDING) {
            conflict(PaymentErrors.REVERSAL_NOT_PENDING, "The request is not pending.")
        }
        return receipt to reversal
    }

    /** The receipt where [actor] may act on it, its member held first (ADR 0067 M19). */
    private fun lock(
        actor: PaymentActor,
        receiptId: UUID,
        permission: String,
    ): Receipt {
        val visibility = visibility(actor, permission)
        val seen =
            receipts
                .find(actor.organisationId, receiptId)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        seen.memberId?.let { checks.holdMember(actor, it) }
        cash.lock(seen)
        return checkNotNull(receipts.find(actor.organisationId, receiptId, forUpdate = true))
    }

    private fun visibility(
        actor: PaymentActor,
        permission: String,
    ) = guard.mutationBranchVisibility(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: PaymentActor,
        receipt: Receipt,
        reversal: ReceiptReversal,
    ) = auditService.record(
        ReceiptAuditCommands.reversal(action, actor.actorId, receipt, reversal),
    )

    private fun denySelfDecision(
        action: String,
        actor: PaymentActor,
        receipt: Receipt,
        reversal: ReceiptReversal,
    ): Nothing =
        deny(
            action,
            actor,
            receipt,
            reversal,
            PaymentErrors.REVERSAL_SELF_DECISION to
                "The person who asked may not decide on this request.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: PaymentActor,
        receipt: Receipt,
        reversal: ReceiptReversal,
        refusal: Pair<String, String>,
    ): Nothing {
        val (code, detail) = refusal
        auditService.recordIndependently(
            ReceiptAuditCommands.reversal(
                action,
                actor.actorId,
                receipt,
                reversal,
                refusalCode = code,
            ),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
