package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A test sub-ledger that reports, per batch, whatever totals a test sets for it (#520). It
 * stands in for a product's own detail, so a control line can be approved against a matching
 * position and refused against a changed one. It answers for the suspense account, of
 * which no module states an opening (ADR 0067).
 */
class OpeningTestSubledgerDetail : OpeningSubledgerDetail {
    val totalsByBatch = ConcurrentHashMap<UUID, List<OpeningDetailTotal>>()

    override val kind: ControlSubledgerKind = ControlSubledgerKind.SUSPENSE

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> = totalsByBatch[batchId].orEmpty()

    /** Every posting this owner was told of, in order. */
    val postings = CopyOnWriteArrayList<OpeningDetailPosting>()

    /** Every reversal this owner was told of, in order. */
    val reversals = CopyOnWriteArrayList<OpeningDetailPosting>()

    /** The batches whose posting this owner refuses to follow. */
    val refusedBatches: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    override fun posted(posting: OpeningDetailPosting) {
        check(posting.batchId !in refusedBatches) { "the test owner refuses this batch" }
        postings += posting
    }

    override fun reversed(posting: OpeningDetailPosting) {
        reversals += posting
    }
}

/** Registers [OpeningTestSubledgerDetail] for the one test context that imports it. */
@TestConfiguration(proxyBeanMethods = false)
class OpeningTestSubledgerDetailConfiguration {
    @Bean
    fun openingTestSubledgerDetail(): OpeningTestSubledgerDetail = OpeningTestSubledgerDetail()
}
