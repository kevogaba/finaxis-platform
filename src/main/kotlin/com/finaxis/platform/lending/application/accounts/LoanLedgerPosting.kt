package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.accounting.JournalReversalOwner
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.springframework.stereotype.Component
import java.util.UUID

/** What one [event] does to [loan]; [reference] names the posting for good. */
data class LoanPosting(
    val loan: LoanAccount,
    val event: LoanPostingEvent,
    val parts: LoanParts,
    val reference: String,
    val mappingSetId: UUID,
    val actorId: UUID,
) {
    override fun toString(): String = "LoanPosting(event=$event)"
}

/**
 * Posts loan movements to the ledger: the facts of a [LoanPostingEvent], whose rule the tenant
 * owns, through the mapping set of the loan's product version, in the loan's own branch. It names
 * no account of the ledger. A journal cannot be erased, so nothing a person typed reaches one.
 */
@Component
class LoanLedgerPosting(
    private val posting: PostingService,
) {
    /**
     * Posts [posted], or returns the receipt of the posting its reference already made. It states
     * every fact of the event, zero where the movement leaves that part alone, and the posting
     * date is the business date, so a repeat on a later day is the same request.
     */
    fun post(posted: LoanPosting): PostingReceipt {
        val loan = posted.loan
        require(posted.event.touches.containsAll(posted.parts.changed)) {
            "${posted.event} does not post every part of the movement."
        }
        return posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(loan.organisationId, loan.branchId, posted.actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = posted.event.name,
                        sourceId = loan.id,
                        idempotencyKey =
                            "${posted.event.name.lowercase()}:${loan.id}:${posted.reference}",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = posted.event.name,
                        facts =
                            posted.event.facts.map { fact ->
                                FinancialFact(
                                    fact.name,
                                    MonetaryAmount(posted.parts.amountOf(fact), loan.currencyCode),
                                    positionReference = loan.loanNumber,
                                )
                            },
                        mappingSetId = posted.mappingSetId,
                    ),
                narrative = "Loan ${loan.loanNumber}",
            ),
        )
    }

    /** Reverses the journal of [movement] in the loan's branch. */
    fun reversal(
        loan: LoanAccount,
        movement: LoanMovement,
        actorId: UUID,
    ): PostingReceipt =
        posting.reverseInTransaction(
            ReversePostingCommand(
                context = AccountingContext(loan.organisationId, loan.branchId, actorId),
                originalJournalEntryId = movement.journalEntryId,
                reason = "Reversal of loan movement ${movement.id}",
                sourceModule = SOURCE_MODULE,
            ),
        )

    /** What the postings of the module share. */
    companion object {
        /** The name every loan posting carries in the ledger. */
        const val SOURCE_MODULE = "lending"
    }
}

/**
 * Lending reverses its own journals: one reversed in accounting alone would leave the loan's
 * balance behind.
 */
@Component
class LoanJournalReversals : JournalReversalOwner {
    override val sourceModule: String = LoanLedgerPosting.SOURCE_MODULE
}
