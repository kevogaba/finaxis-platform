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

/** The loan that an offset pays: the lender's [reference] of it and the branch that keeps it. */
data class PaidLoan(
    val reference: String,
    val branchId: UUID,
)

/** An [amount] that moves between two accounts, posted once for [transferId]. */
data class TransferPosting(
    val transferId: UUID,
    val from: DepositAccount,
    val to: DepositAccount,
    val event: DepositPostingEvent,
    val amount: BigDecimal,
    val mappingSetId: UUID,
    val actorId: UUID,
) {
    override fun toString(): String = "TransferPosting(transferId=$transferId)"
}

/** What was payable to a member and goes into their account [to]. */
data class PayablePosting(
    val credit: PayableCredit,
    val to: DepositAccount,
    val mappingSetId: UUID,
) {
    override fun toString(): String = "PayablePosting(credit=$credit)"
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

    /**
     * Posts [posted] as one posting of the product the money leaves. What leaves and what arrives
     * are two facts, each in its own account's branch, so accounts of two branches get a journal
     * each.
     */
    fun transfer(posted: TransferPosting): PostingReceipt {
        val from = posted.from
        return posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(from.organisationId, from.branchId, posted.actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = "DEPOSIT_TRANSFER",
                        sourceId = posted.transferId,
                        idempotencyKey = "transfer:${posted.transferId}",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = posted.event.name,
                        facts =
                            listOf(OUT_FACT to from, IN_FACT to posted.to).map { (code, account) ->
                                FinancialFact(
                                    code,
                                    MonetaryAmount(posted.amount, account.currencyCode),
                                    positionReference = account.accountNumber,
                                    branchId = account.branchId,
                                )
                            },
                        productClass = from.productType.name,
                        mappingSetId = posted.mappingSetId,
                    ),
                narrative =
                    "Deposit transfer ${from.accountNumber} to ${posted.to.accountNumber}",
            ),
        )
    }

    /**
     * Posts money out of what is payable to members in the branch that owes it, and into the
     * member's savings in the branch of the account, as [transfer] does between accounts.
     */
    fun payable(posted: PayablePosting): PostingReceipt {
        val to = posted.to
        val credit = posted.credit
        val amount = MonetaryAmount(credit.amount, to.currencyCode)
        return posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(to.organisationId, credit.branchId, credit.actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = credit.origin.name,
                        sourceId = credit.sourceId,
                        idempotencyKey = credit.reference,
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = credit.origin.event.name,
                        facts =
                            listOf(
                                FinancialFact(OUT_FACT, amount, branchId = credit.branchId),
                                FinancialFact(
                                    IN_FACT,
                                    amount,
                                    positionReference = to.accountNumber,
                                    branchId = to.branchId,
                                ),
                            ),
                        productClass = to.productType.name,
                        mappingSetId = posted.mappingSetId,
                    ),
                narrative = "${credit.origin.label} to deposit account ${to.accountNumber}",
            ),
        )
    }

    /**
     * Posts [posted], which pays [loan]: what leaves the account and what the loan receives are
     * two facts, each in its own branch and under its own name, as [transfer] does.
     */
    fun payLoan(
        posted: DepositPosting,
        loan: PaidLoan,
    ): PostingReceipt {
        val account = posted.account
        val amount = MonetaryAmount(posted.amount, account.currencyCode)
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
                                    OUT_FACT,
                                    amount,
                                    positionReference = account.accountNumber,
                                    branchId = account.branchId,
                                ),
                                FinancialFact(
                                    IN_FACT,
                                    amount,
                                    positionReference = loan.reference,
                                    branchId = loan.branchId,
                                ),
                            ),
                        productClass = account.productType.name,
                        mappingSetId = posted.mappingSetId,
                    ),
                narrative = "Loan paid from deposit account ${account.accountNumber}",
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

        /** The fact of what leaves one account for another. */
        const val OUT_FACT = "DEPOSIT_OUT"

        /** The fact of what arrives from another account. */
        const val IN_FACT = "DEPOSIT_IN"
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
