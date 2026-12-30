package com.finaxis.platform.deposits.application.account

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
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** An [amount] of one [event] to post for [account]; [reference] names the posting for good. */
data class DepositPosting(
    val account: DepositAccount,
    val event: DepositPostingEvent,
    val amount: BigDecimal,
    val reference: String,
    val mappingSetId: UUID,
    val actorId: UUID,
) {
    override fun toString(): String = "DepositPosting(event=$event)"
}

/**
 * Posts deposit movements to the ledger: facts of a [DepositPostingEvent], whose rule the tenant
 * owns, through the mapping set of the product's terms, in the account's own branch. It names no
 * account of the ledger. A journal cannot be erased, so nothing a person typed reaches one.
 */
@Component
class DepositLedgerPosting(
    private val posting: PostingService,
) {
    /**
     * Posts [posted], or returns the receipt of the posting its reference already made. The posting
     * date is the business date, never stated, so a repeat on a later day is the same request.
     */
    fun post(posted: DepositPosting): PostingReceipt {
        val account = posted.account
        return posting.post(
            PostFinancialFactsCommand(
                context =
                    AccountingContext(account.organisationId, account.branchId, posted.actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = posted.event.name,
                        sourceId = account.id,
                        idempotencyKey =
                            "${posted.event.name.lowercase()}:${account.id}:${posted.reference}",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = posted.event.name,
                        facts =
                            listOf(
                                FinancialFact(
                                    DEPOSIT_FACT,
                                    MonetaryAmount(posted.amount, account.currencyCode),
                                    positionReference = account.accountNumber,
                                ),
                            ),
                        productClass = account.productType.name,
                        mappingSetId = posted.mappingSetId,
                    ),
                narrative = "Deposit account ${account.accountNumber}",
            ),
        )
    }

    /** Reverses the journal of [movement] in the account's branch. */
    fun reversal(
        account: DepositAccount,
        movement: DepositMovement,
        actorId: UUID,
    ): PostingReceipt =
        posting.reverseInTransaction(
            ReversePostingCommand(
                context = AccountingContext(account.organisationId, account.branchId, actorId),
                originalJournalEntryId = movement.journalEntryId,
                reason = "Reversal of deposit movement ${movement.id}",
                sourceModule = SOURCE_MODULE,
            ),
        )

    /** What the postings of the module share. */
    companion object {
        /** The name every deposit posting carries in the ledger. */
        const val SOURCE_MODULE = "deposits"

        /** The fact a posting rule of a deposit event reads. */
        const val DEPOSIT_FACT = "DEPOSIT"
    }
}

/**
 * Deposits reverses its own journals: one reversed in accounting alone would leave the member's
 * balance behind.
 */
@Component
class DepositJournalReversals : JournalReversalOwner {
    override val sourceModule: String = DepositLedgerPosting.SOURCE_MODULE
}
