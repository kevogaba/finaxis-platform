package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.member.MemberExitClearance
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.payments.application.cheque.ChequeStore
import com.finaxis.platform.payments.application.receipt.ReceiptReversalStore
import com.finaxis.platform.payments.application.receipt.ReceiptStore
import com.finaxis.platform.payments.application.suspense.SuspenseResolutionStore
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What payments say of a member who is leaving (#572, ADR 0067 M7): the exit waits until every
 * payout is confirmed, failed or cancelled, until a proposal on where they are paid is decided and,
 * from #573, until nothing is held for them and no receipt of theirs waits to be undone; from #577
 * also until it is decided whether unidentified money is theirs, and from
 * #580 until every cheque they paid with has cleared or bounced. All of those take the
 * member's row first, which the exit holds.
 */
@Service
class PayoutExitClearance(
    private val payouts: PayoutStore,
    private val accounts: MemberPayoutAccountStore,
    private val receipts: ReceiptStore,
    private val reversals: ReceiptReversalStore,
    private val resolutions: SuspenseResolutionStore,
    private val cheques: ChequeStore,
) : MemberExitClearance {
    override val product: String = "payments"

    override fun blockers(exit: MemberExitFacts): Set<String> =
        setOfNotNull(
            PAYOUT_OPEN.takeIf { payouts.isOpenFor(exit.organisationId, exit.memberId) },
            ACCOUNT_PENDING.takeIf { accounts.isWaiting(exit.organisationId, exit.memberId) },
            MONEY_HELD.takeIf {
                receipts.heldFor(exit.organisationId, exit.memberId).isNotEmpty()
            },
            REVERSAL_PENDING.takeIf {
                reversals.isWaitingFor(exit.organisationId, exit.memberId)
            },
            SUSPENSE_PENDING.takeIf {
                resolutions.isWaitingFor(exit.organisationId, exit.memberId)
            },
            CHEQUE_UNCLEARED.takeIf {
                cheques.isUnclearedFor(exit.organisationId, exit.memberId)
            },
        )

    /** Nothing is left to settle: an approved account stays, for what is owed after the exit. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun settle(
        exit: MemberExitFacts,
        actorId: UUID,
    ) = Unit

    /** Why an exit waits for payments. */
    companion object {
        /** A payout has not reached the member, nor failed. */
        const val PAYOUT_OPEN = "payout_open"

        /** A proposed bank or mobile-money account waits for a decision. */
        const val ACCOUNT_PENDING = "payout_account_pending"

        /** The society still holds money for the member. */
        const val MONEY_HELD = "money_held"

        /** Undoing one of the member's receipts waits for a decision. */
        const val REVERSAL_PENDING = "receipt_reversal_pending"

        /** Somebody said that unidentified money is the member's, and it waits for a decision. */
        const val SUSPENSE_PENDING = "suspense_resolution_pending"

        /** The bank has not answered for a cheque the member paid with. */
        const val CHEQUE_UNCLEARED = "cheque_uncleared"
    }
}
