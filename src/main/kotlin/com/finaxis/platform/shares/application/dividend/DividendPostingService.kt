package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.application.posting.PostingTransactions
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Posts an approved dividend in batches, in the background (#562, ADR 0064 S6, S21). It checks no
 * permission: only the job an approval queued calls it, and it acts for the approver.
 *
 * Each batch is one unit of work: its journals and its allocations commit together or not at all.
 * A later run finds only what is left, so a retry never posts a batch twice.
 */
@Service
class DividendPostingService(
    private val transactions: PostingTransactions,
    private val batches: DividendBatchPosting,
) {
    /** Posts what is left of [declarationId], then marks it posted. */
    fun post(
        organisationId: UUID,
        declarationId: UUID,
    ) {
        var next = batches.next(organisationId, declarationId)
        while (next != null) {
            val batch = next
            transactions.execute("Posting a dividend") {
                batches.post(organisationId, declarationId, batch)
            }
            next = batches.next(organisationId, declarationId)
        }
        batches.finish(organisationId, declarationId)
    }
}
