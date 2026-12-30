package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.PayoutStatus
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Posts one payout out of a settlement account, in its caller's posting transaction (#572). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class PayoutIssuing(
    private val posting: PostingService,
    private val payouts: PayoutStore,
) {
    /**
     * Posts [payoutId] in the branch of [account] and marks it issued. A repeat replays the
     * posting and changes nothing.
     */
    fun issue(
        account: SettlementAccount,
        payoutId: UUID,
        actorId: UUID,
    ): PostingReceipt {
        val payout =
            checkNotNull(payouts.find(account.organisationId, payoutId, forUpdate = true))
        val receipt = post(account, payout, actorId)
        if (payout.status == PayoutStatus.APPROVED) {
            val journal = receipt.journals.single { it.branchId == account.branchId }
            payouts.markIssued(
                payout,
                PayoutIssue(journal.journalEntryId, account.id, tillSessionId = null),
                actorId,
            )
        }
        return receipt
    }

    private fun post(
        account: SettlementAccount,
        payout: Payout,
        actorId: UUID,
    ): PostingReceipt {
        val event = PaymentPostingEvent.PAYOUT_ISSUED.name
        val amount = MonetaryAmount(payout.amount, payout.currencyCode)
        return posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(payout.organisationId, account.branchId, actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = TillCash.SOURCE_MODULE,
                        sourceType = event,
                        sourceId = payout.id,
                        idempotencyKey = "payout:${payout.id}",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = event,
                        facts =
                            listOf(
                                FinancialFact(
                                    CLEARED_FACT,
                                    amount = amount,
                                    positionReference = payout.number,
                                    branchId = payout.branchId,
                                ),
                                FinancialFact(
                                    PAID_FACT,
                                    amount = amount,
                                    positionReference = account.code,
                                    branchId = account.branchId,
                                ),
                            ),
                        mappingSetId = account.mappingSetId,
                    ),
                narrative = "Payout ${payout.number}",
            ),
        )
    }

    private companion object {
        const val CLEARED_FACT = "PAYOUT_CLEARED"
        const val PAID_FACT = "PAYOUT_PAID"
    }
}

/** Gives the money of a payout that did not reach its member back to the product (#572). */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class PayoutReturns(
    private val posting: PostingService,
    private val accounts: SettlementAccountStore,
    private val sources: PayoutSources,
) {
    /**
     * Undoes the posting that issued the failed [payout], in every branch it touched, and returns
     * the journal that did.
     */
    fun reverseIssue(
        payout: Payout,
        actorId: UUID,
    ): UUID {
        val issue = checkNotNull(payout.issue) { "A payout that was not issued cannot fail." }
        val organisation = payout.organisationId
        val account =
            checkNotNull(
                issue.settlementAccountId?.let { accounts.find(organisation, it) },
            ) { "Only a payout out of a settlement account fails." }
        val receipt =
            actingFor(organisation, actorId, account.branchId) {
                posting.reverseInTransaction(
                    ReversePostingCommand(
                        context = AccountingContext(organisation, account.branchId, actorId),
                        originalJournalEntryId = issue.journalId,
                        reason = "Payout ${payout.number} failed: ${payout.failureCode}",
                        sourceModule = TillCash.SOURCE_MODULE,
                    ),
                )
            }
        check(!receipt.replayed) { "The posting of a payout that had not failed was reversed." }
        return receipt.journalEntryId
    }

    /** Whether the product of [payout] lets it be paid by [channel]. */
    fun allows(
        payout: Payout,
        channel: PayoutChannel,
    ): Boolean = sources.allows(payout, channel)

    /** Has the product of [payout] take its money back. */
    fun toSource(
        payout: Payout,
        actorId: UUID,
    ) = sources.returned(payout, actorId)
}

/**
 * Posts the payouts of an approved batch in the background (#572, ADR 0067 M4). It checks no
 * permission: only the job an approval queued calls it, and it posts in the name of the approver.
 *
 * Each payout is one unit of work. A later run finds only what is left, so a retry never posts one
 * twice, and one that cannot be posted never undoes another.
 */
@Service
class PayoutBatchIssuing(
    private val transactions: PostingTransactions,
    private val batches: PayoutBatchStore,
    private val accounts: SettlementAccountStore,
    private val issuing: PayoutIssuing,
) {
    /** Posts what is left of the batch. */
    fun run(
        organisationId: UUID,
        batchId: UUID,
    ) {
        val batch = checkNotNull(batches.find(organisationId, batchId)) { "Unknown batch." }
        val approver = checkNotNull(batch.decision) { "The batch was not approved." }.by
        val account = checkNotNull(accounts.find(organisationId, batch.settlementAccountId))
        batches.payoutIds(batch, PayoutStatus.APPROVED).forEach { payoutId ->
            actingFor(organisationId, approver, account.branchId) {
                transactions.execute("Issuing a payout") {
                    issuing.issue(account, payoutId, approver)
                }
            }
        }
    }
}
