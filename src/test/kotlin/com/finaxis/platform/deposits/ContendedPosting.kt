package com.finaxis.platform.deposits

import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.application.ConflictException
import org.springframework.context.ApplicationContext

/** Transactions of which every one called [contended] loses its race with others each time. */
class ContendedPosting(
    context: ApplicationContext,
    private val contended: String,
) : PostingTransactions(context.getBean(PostingTransactionBoundary::class.java)) {
    override fun run(
        operation: String,
        work: Runnable,
    ) {
        if (operation == contended) {
            throw ConflictException(PostingErrorCodes.POSTING_RETRIES_EXHAUSTED, "It lost.")
        }
        super.run(operation, work)
    }
}
