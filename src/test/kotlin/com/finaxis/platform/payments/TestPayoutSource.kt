package com.finaxis.platform.payments

import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.payments.PayoutSource
import com.finaxis.platform.common.payments.ReturnedPayout
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A product for the tests of payouts (#572). It takes its money back as the port asks: it reverses
 * the journal that released it.
 */
class TestPayoutSource(
    private val posting: ObjectProvider<PostingService>,
) : PayoutSource {
    override val sourceModule: String = MODULE

    /** What came back, in order; other tests of the same context add to it. */
    val returned = CopyOnWriteArrayList<ReturnedPayout>()

    /** The tenants whose money it refuses to take back. */
    val refusing: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    override fun returned(payout: ReturnedPayout) {
        posting.getObject().reverseInTransaction(
            ReversePostingCommand(
                context =
                    AccountingContext(payout.organisationId, payout.branchId, payout.actorId),
                originalJournalEntryId = payout.sourceJournalId,
                reason = "The payout did not arrive",
                sourceModule = MODULE,
            ),
        )
        check(payout.organisationId !in refusing) { "The test product refuses the money." }
        returned += payout
    }

    companion object {
        /** The `sourceModule` of its postings. */
        const val MODULE = "test_product"
    }
}

/** Registers [TestPayoutSource] and the products that take a member's money, for who imports it. */
@TestConfiguration(proxyBeanMethods = false)
class PayoutSourceTestConfiguration {
    @Bean
    fun testPayoutSource(posting: ObjectProvider<PostingService>) = TestPayoutSource(posting)

    @Bean
    fun testLoanObligations(posting: ObjectProvider<PostingService>) =
        LedgerObligationProvider(ObligationType.LOAN, posting)

    @Bean
    fun testDepositObligations(posting: ObjectProvider<PostingService>) =
        LedgerObligationProvider(ObligationType.DEPOSIT, posting)
}
