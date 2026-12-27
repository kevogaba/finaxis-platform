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
import com.finaxis.platform.shares.DividendPayment
import com.finaxis.platform.shares.ShareOffsetDivision
import com.finaxis.platform.shares.application.dividend.DividendBatch
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** The parts of a loan an offset can pay, each with the event that posts it (ADR 0064 S10). */
enum class ShareLoanPart(
    internal val event: SharePostingEvent,
    internal val of: (ShareOffsetDivision) -> BigDecimal,
) {
    /** Fees due on the loan. */
    FEES(SharePostingEvent.SHARE_OFFSET_FEES, ShareOffsetDivision::fees),

    /** Interest due on the loan. */
    INTEREST(SharePostingEvent.SHARE_OFFSET_INTEREST, ShareOffsetDivision::interest),

    /** What was lent. */
    PRINCIPAL(SharePostingEvent.SHARE_OFFSET_PRINCIPAL, ShareOffsetDivision::principal),
}

/** The [amount] of one [part] of the loan that [offset] pays. */
data class OffsetPosting(
    val offset: ShareOffset,
    val part: ShareLoanPart,
    val amount: BigDecimal,
    val loanBranchId: UUID,
) {
    /** Names the movement and the posting for good. */
    val reference: String =
        "${ShareMovementService.OFFSET_REFERENCE}${offset.id}:${part.name.lowercase()}"
}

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
        grown(
            account,
            amount,
            SharePostingEvent.SHARE_CONTRIBUTION,
            "contribution:${account.id}:$sourceReference",
            mappingSetId,
            actorId,
        )

    /** Posts [amount] of a dividend as shares of [account], once for each [sourceReference]. */
    fun reinvestment(
        account: ShareAccount,
        amount: BigDecimal,
        sourceReference: String,
        mappingSetId: UUID,
        actorId: UUID,
    ): PostingReceipt =
        grown(
            account,
            amount,
            SharePostingEvent.DIVIDEND_REINVESTMENT,
            sourceReference,
            mappingSetId,
            actorId,
        )

    /** Posts [amount] of [event], which adds to [account], in the account's branch. */
    @Suppress("LongParameterList") // Named by its two callers above.
    private fun grown(
        account: ShareAccount,
        amount: BigDecimal,
        event: SharePostingEvent,
        idempotencyKey: String,
        mappingSetId: UUID,
        actorId: UUID,
    ): PostingReceipt =
        posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(account.organisationId, account.branchId, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = event.name,
                        sourceId = account.id,
                        idempotencyKey = idempotencyKey,
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = event.name,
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
                narrative =
                    if (event == SharePostingEvent.SHARE_CONTRIBUTION) {
                        "Share contribution ${account.accountNumber}"
                    } else {
                        "Dividend to shares ${account.accountNumber}"
                    },
            ),
        )

    /**
     * Posts the transfer [transferId] of [amount] in the branch of [from], as one posting: what
     * leaves and what arrives are two facts, each in its own account's branch, so accounts of two
     * branches get a journal each (ADR 0064 S17).
     */
    @Suppress("LongParameterList") // Named at its one call.
    fun transfer(
        transferId: UUID,
        from: ShareAccount,
        to: ShareAccount,
        amount: BigDecimal,
        mappingSetId: UUID,
        actorId: UUID,
    ): PostingReceipt =
        posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(from.organisationId, from.branchId, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = "SHARE_TRANSFER",
                        sourceId = transferId,
                        idempotencyKey = "transfer:$transferId",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = SharePostingEvent.SHARE_TRANSFER.name,
                        facts =
                            listOf(SHARES_OUT_FACT to from, SHARES_IN_FACT to to)
                                .map { (code, account) ->
                                    FinancialFact(
                                        code = code,
                                        amount = MonetaryAmount(amount, account.currencyCode),
                                        positionReference = account.accountNumber,
                                        branchId = account.branchId,
                                    )
                                },
                        productClass = from.shareClass.name,
                        mappingSetId = mappingSetId,
                    ),
                narrative = "Share transfer ${from.accountNumber} to ${to.accountNumber}",
            ),
        )

    /**
     * Posts one part of an offset in the branch of the account of [ready], as one posting of two
     * facts: the shares taken, and the debt paid, which belongs to the loan and to its branch.
     */
    fun offset(
        posted: OffsetPosting,
        ready: ReadyOffset,
        actorId: UUID,
    ): PostingReceipt {
        val account = ready.account
        val amount = MonetaryAmount(posted.amount, account.currencyCode)
        return posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(account.organisationId, account.branchId, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = "SHARE_OFFSET",
                        sourceId = posted.offset.id,
                        idempotencyKey = posted.reference,
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = posted.part.event.name,
                        facts =
                            listOf(
                                FinancialFact(
                                    SHARES_FACT,
                                    amount,
                                    positionReference = account.accountNumber,
                                    branchId = account.branchId,
                                ),
                                FinancialFact(
                                    DEBT_FACT,
                                    amount,
                                    positionReference = posted.offset.grounds.loanReference,
                                    branchId = posted.loanBranchId,
                                ),
                            ),
                        productClass = account.shareClass.name,
                        mappingSetId = ready.terms.mappingSetId,
                    ),
                narrative = "Share offset ${account.accountNumber}",
            ),
        )
    }

    /**
     * Posts [amount] of [event] for [batch], at institution level: what a dividend draws on and
     * what it leaves payable belong to the whole society until a member is paid out (S6).
     */
    @Suppress("LongParameterList") // Named at its two calls.
    fun dividend(
        declaration: DividendDeclaration,
        batch: DividendBatch,
        event: SharePostingEvent,
        amount: BigDecimal,
        mappingSetId: UUID,
        actorId: UUID,
    ): PostingReceipt =
        posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(declaration.organisationId, null, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = event.name,
                        sourceId = declaration.id,
                        idempotencyKey = "${event.name.lowercase()}:${declaration.id}:${batch.key}",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = event.name,
                        facts =
                            listOf(
                                FinancialFact(
                                    DIVIDEND_FACT,
                                    MonetaryAmount(amount, batch.currencyCode),
                                ),
                            ),
                        productClass = batch.shareClass.name,
                        mappingSetId = mappingSetId,
                    ),
                narrative = "Dividend ${declaration.id}",
            ),
        )

    /**
     * Posts [payment] from what is payable to the member to where payouts are paid from, in the
     * account's branch. [reference] names it for good.
     */
    fun dividendPayout(
        payment: DividendPayment,
        reference: String,
        shareClass: ShareClass,
        mappingSetId: UUID,
    ): PostingReceipt =
        posting.post(
            PostFinancialFactsCommand(
                context =
                    AccountingContext(payment.organisationId, payment.branchId, payment.actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = SharePostingEvent.DIVIDEND_PAYOUT.name,
                        sourceId = payment.allocationId,
                        idempotencyKey = reference,
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = SharePostingEvent.DIVIDEND_PAYOUT.name,
                        facts =
                            listOf(
                                FinancialFact(
                                    DIVIDEND_FACT,
                                    MonetaryAmount(payment.amount, payment.currencyCode),
                                ),
                            ),
                        productClass = shareClass.name,
                        mappingSetId = mappingSetId,
                    ),
                narrative = "Dividend to be paid out",
            ),
        )

    /** Takes back what [journalId] sent on its way in [branchId]: it never reached the member. */
    fun payoutReturned(
        organisationId: UUID,
        branchId: UUID,
        journalId: UUID,
        actorId: UUID,
    ): PostingReceipt =
        posting.reverseInTransaction(
            ReversePostingCommand(
                context = AccountingContext(organisationId, branchId, actorId),
                originalJournalEntryId = journalId,
                reason = "The payout did not reach the member",
                sourceModule = SOURCE_MODULE,
            ),
        )

    /** Reverses [journalId], one of those [declaration] wrote. */
    fun dividendReversal(
        declaration: DividendDeclaration,
        journalId: UUID,
        actorId: UUID,
    ): PostingReceipt =
        posting.reverseInTransaction(
            ReversePostingCommand(
                context = AccountingContext(declaration.organisationId, null, actorId),
                originalJournalEntryId = journalId,
                reason = "Reversal of dividend ${declaration.id}",
                sourceModule = SOURCE_MODULE,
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
        private const val SHARES_OUT_FACT = "SHARE_CAPITAL_OUT"
        private const val SHARES_IN_FACT = "SHARE_CAPITAL_IN"
        private const val DEBT_FACT = "LOAN_PAID"
        private const val DIVIDEND_FACT = "DIVIDEND"
    }
}
