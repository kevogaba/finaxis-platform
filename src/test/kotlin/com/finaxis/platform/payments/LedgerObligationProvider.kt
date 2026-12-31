package com.finaxis.platform.payments

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.payments.ObligationType
import org.springframework.beans.factory.ObjectProvider
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A product for the tests of receipts (#573) that posts what it takes, out of the clearing account
 * and in the obligation's own branch, as the port asks. What a member owes is what a test says.
 */
class LedgerObligationProvider(
    override val type: ObligationType,
    private val posting: ObjectProvider<PostingService>,
) : ObligationProvider {
    /** What each member owes. */
    val owed = ConcurrentHashMap<UUID, List<Obligation>>()

    /** The mapping set of each tenant, which the test's rule needs. */
    val mappingSets = ConcurrentHashMap<UUID, UUID>()

    /** The branch each tenant's obligations are in, for a reversal, which names none. */
    val branches = ConcurrentHashMap<UUID, UUID>()

    /** The members whose money it takes none of. */
    val refusing: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /** Its references are `LOAN-1` and the like: an id is the real product's. */
    override fun owns(reference: String): Boolean = reference.startsWith("${type.name}-")

    override fun obligationsOf(query: ObligationQuery): List<Obligation> =
        owed[query.memberId].orEmpty()

    override fun apply(payment: ObligationPayment): ObligationOutcome {
        if (payment.memberId in refusing) return ObligationOutcome.Declined("test.refused")
        val branch = owed.getValue(payment.memberId).single { it.reference == payment.reference }
        val receipt =
            posting.getObject().post(
                PostFinancialFactsCommand(
                    context =
                        AccountingContext(payment.organisationId, branch.branchId, payment.actorId),
                    source =
                        AccountingSourceReference(
                            sourceModule = TestPayoutSource.MODULE,
                            sourceType = EVENT,
                            sourceId = payment.memberId,
                            idempotencyKey = payment.paymentReference,
                        ),
                    intent =
                        PostingIntent.Facts(
                            eventCode = EVENT,
                            facts =
                                listOf(FinancialFact(PAID, MonetaryAmount(payment.amount, "KES"))),
                            mappingSetId = mappingSets.getValue(payment.organisationId),
                        ),
                    narrative = "Taken by the test product",
                ),
            )
        return ObligationOutcome.Applied(receipt.journalEntryId)
    }

    override fun reverse(reversal: ObligationReversal): UUID {
        val branch = checkNotNull(branches[reversal.organisationId])
        return posting
            .getObject()
            .reverseInTransaction(
                ReversePostingCommand(
                    context =
                        AccountingContext(reversal.organisationId, branch, reversal.actorId),
                    originalJournalEntryId = reversal.journalEntryId,
                    reason = "Given back by the test product",
                    sourceModule = TestPayoutSource.MODULE,
                ),
            ).journalEntryId
    }

    companion object {
        /** The event of what it posts. */
        const val EVENT = "TEST_OBLIGATION_PAID"

        /** The one fact of [EVENT]. */
        const val PAID = "PAID"
    }
}
