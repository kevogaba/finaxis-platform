package com.finaxis.platform.accounting.adapter.inbound.idempotency

import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.common.web.idempotency.IdempotencyResponse
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionBoundary
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import org.springframework.stereotype.Component

/**
 * Accounting's implementation of the `SERIALIZABLE` idempotency transaction (#358): the HTTP
 * idempotency executor and the controller body run inside [PostingTransactionBoundary], so an
 * `@IdempotentMutation(transaction = SERIALIZABLE)` route posts, reverses, approves or reconciles
 * in the one transaction the boundary opened and retries.
 *
 * Call order: boundary (retry, then `SERIALIZABLE` transaction) -> executor joins and acquires the
 * key -> controller body -> executor completes the key -> commit. The idempotency row, the journal
 * and any product sub-ledger write commit or roll back together (ADR 0018), and a serialization
 * failure - statement-level or raised by `COMMIT` - rolls back the attempt's `IN_PROGRESS` row and
 * its advisory lock with everything else, so the retry re-acquires the key from the top. The
 * controller body must therefore call the joining entries (`PostingService.post`,
 * `PostingService.reverseInTransaction`, `ManualJournalService.approveInTransaction`,
 * `ControlAccountReconciliationService.run`), never a self-opening one: the boundary refuses to
 * nest. The retry budget and the named `accounting.posting_retries_exhausted` refusal are the
 * boundary's own. See ADR 0025 (amendment #358).
 */
@Component
class PostingIdempotencyTransactionBoundary(
    private val boundary: PostingTransactionBoundary,
) : IdempotencyTransactionBoundary {
    override val mode: IdempotencyTransactionMode = IdempotencyTransactionMode.SERIALIZABLE

    /** Every accounting route is a write that owns its isolation (ADR 0025, #388). */
    override val modulePackage: String = ACCOUNTING_PACKAGE

    override fun execute(
        operation: String,
        work: () -> IdempotencyResponse,
    ): IdempotencyResponse = boundary.execute(operation, work)
}

private const val ACCOUNTING_PACKAGE = "com.finaxis.platform.accounting"
