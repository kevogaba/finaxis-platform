package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * Posts share movements to the ledger: facts of a [SharePostingEvent], whose rule the tenant owns,
 * through the mapping set of the product's terms. It names no account of the ledger. A journal
 * cannot be erased, so nothing a person typed reaches one (ADR 0064 S18).
 */
@Component
class ShareLedgerPosting(
    private val posting: PostingService,
) {
    /**
     * Posts a contribution of [amount], or returns the receipt of the posting [sourceReference]
     * already made on the account. The posting date is the business date, never stated, so that a
     * repeat on a later day is the same request.
     */
    fun contribution(
        account: ShareAccount,
        amount: BigDecimal,
        sourceReference: String,
        mappingSetId: UUID,
        actorId: UUID,
    ): PostingReceipt =
        posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(account.organisationId, account.branchId, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = "SHARE_CONTRIBUTION",
                        sourceId = account.id,
                        idempotencyKey = "contribution:${account.id}:$sourceReference",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = SharePostingEvent.SHARE_CONTRIBUTION.name,
                        facts =
                            listOf(
                                FinancialFact(
                                    SHARES_FACT,
                                    MonetaryAmount(amount, account.currencyCode),
                                    positionReference = account.accountNumber,
                                ),
                            ),
                        productClass = account.shareClass.name,
                        mappingSetId = mappingSetId,
                    ),
                narrative = "Share contribution ${account.accountNumber}",
            ),
        )

    /** Reverses the journal of [movement] in the account's branch. */
    fun reversal(
        account: ShareAccount,
        movement: ShareMovement,
        actorId: UUID,
    ): PostingReceipt =
        posting.reverseInTransaction(
            ReversePostingCommand(
                context = AccountingContext(account.organisationId, account.branchId, actorId),
                originalJournalEntryId = movement.journalEntryId,
                reason = "Reversal of share movement ${movement.id}",
                sourceModule = SOURCE_MODULE,
            ),
        )

    /** What the postings of the module share. */
    companion object {
        /** The name every share posting carries in the ledger. */
        const val SOURCE_MODULE = "shares"
        private const val SHARES_FACT = "SHARE_CAPITAL"
    }
}
