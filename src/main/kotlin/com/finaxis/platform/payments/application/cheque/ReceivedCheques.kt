package com.finaxis.platform.payments.application.cheque

import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.Receipt
import com.finaxis.platform.payments.application.receipt.ReceiptChecks
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.ChequeStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A cheque that waits for the bank, locked with its receipt and its member. */
data class HeldCheque(
    val cheque: Cheque,
    val receipt: Receipt,
    val standing: MemberStandingStatus,
)

/** Finds and locks the cheques members paid with (#580), in the order of ADR 0067 M19. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceivedCheques(
    private val cheques: ChequeStore,
    private val receipts: ReceiptStore,
    private val checks: ReceiptChecks,
) {
    /** The cheque, locked, at a branch [visibility] covers. */
    fun lock(
        actor: PaymentActor,
        chequeId: UUID,
        visibility: PaymentBranchVisibility,
    ): HeldCheque {
        val seen =
            cheques
                .find(actor.organisationId, chequeId)
                ?.takeIf { visibility.covers(it.subject.branchId) }
                ?: throw unseen(visibility)
        if (seen.direction != ChequeDirection.IN) {
            conflict(PaymentErrors.CHEQUE_STATE, "The society drew this cheque itself.")
        }
        return hold(actor, seen)
    }

    /** Locks [seen] and refuses one the bank has answered for already. */
    fun hold(
        actor: PaymentActor,
        seen: Cheque,
    ): HeldCheque {
        requireWaiting(seen)
        val standing = checks.holdMember(actor, checkNotNull(seen.subject.memberId))
        val receiptId = checkNotNull(seen.receiptId)
        val receipt =
            checkNotNull(receipts.find(actor.organisationId, receiptId, forUpdate = true))
        val cheque = checkNotNull(cheques.find(actor.organisationId, seen.id, forUpdate = true))
        requireWaiting(cheque)
        return HeldCheque(cheque, receipt, standing)
    }

    private fun requireWaiting(cheque: Cheque) {
        if (cheque.status != ChequeStatus.RECEIVED) {
            conflict(PaymentErrors.CHEQUE_STATE, "The cheque is ${cheque.status}.")
        }
    }
}
