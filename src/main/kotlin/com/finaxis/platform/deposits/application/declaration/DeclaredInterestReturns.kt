package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.deposits.domain.DeclarationStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Owes a member their declared interest again when its payout did not reach them (#593, ADR 0068
 * N6). What was withheld stays withheld, and the next payment sends the rest once more.
 *
 * Locks: the declaration, the share.
 */
@Component
class DeclaredInterestReturns(
    private val declarations: InterestDeclarationStore,
    private val shares: InterestPaymentStore,
    private val ledger: DeclaredInterestPosting,
) {
    /** Takes back the payment of the share [allocationId], in the transaction of its caller. */
    fun returned(
        payout: ReturnedPayout,
        allocationId: UUID,
    ) {
        val organisationId = payout.organisationId
        val declaration =
            checkNotNull(
                declarations.find(
                    organisationId,
                    shares.declarationOf(organisationId, allocationId),
                    forUpdate = true,
                ),
            )
        val reversal =
            ledger.reversal(
                organisationId,
                BranchJournal(payout.branchId, payout.sourceJournalId),
                payout.actorId,
                declaration.id,
            )
        shares.returned(
            declaration,
            allocationId,
            PaidWith(reversal.journalEntryId, reversal.businessDate, payout.actorId),
        )
        if (declaration.status == DeclarationStatus.PAID) {
            declarations.advance(declaration, DeclarationStatus.PAYING, payout.actorId)
        }
    }
}
