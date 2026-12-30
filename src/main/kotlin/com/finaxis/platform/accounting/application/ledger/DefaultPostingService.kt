package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.common.application.ForbiddenOperationException
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * The public posting API over the internal engine.
 *
 * A product module's intent is turned into legs by the [PostingLegResolver] against the rule
 * version effective on the resolved posting date, and everything else - context, tenant, period,
 * accounts, balance, idempotency, numbering, the verification read - is the engine's.
 *
 * `MANDATORY` propagation on [post] and [reverseInTransaction], not `REQUIRED`: a posting must join
 * the transaction that owns the business mutation, and a call from outside one is a caller defect
 * rather than something to silently wrap in a transaction of its own (`INV-12`). [reverse] is
 * different: it is an accountant's operation with no enclosing business transaction, so it hands
 * the work to [PostingTransactionBoundary], which opens one. Every declaration rolls back for any
 * [Throwable], a checked exception included (#357). The class-level annotation is kept because it
 * is what the Kotlin Spring plugin opens this `@Bean`-wired class for; removing it would leave the
 * class `final` and every annotation on it inert.
 *
 * No `journal.*` permission is checked here. The catalogue has no code for automated posting -
 * `journal.approve` is the manual-journal checker's code - and the product module holds the
 * business permission for the transaction it is recording. What is checked is the context, the
 * tenant's postability, and the break-glass code for a backdated posting.
 *
 * **The caller must have opened its transaction through [PostingTransactionBoundary].** The
 * posting path runs at `SERIALIZABLE`, and [PostingEngine] asks the database what is actually in
 * force and refuses anything weaker with `accounting.snapshot_isolation_unavailable`. An isolation
 * attribute is deliberately *not* declared on [post]: `MANDATORY` means the transaction is always
 * the caller's, and Spring drops a declared isolation without a word when a method joins one
 * already open, so the annotation would be a lie in exactly the case it was written for. The one
 * place the level is declared is
 * [com.finaxis.platform.accounting.application.ledger.SerializablePostingTransaction], which the
 * boundary calls.
 */
@Transactional(rollbackFor = [Throwable::class])
class DefaultPostingService(
    private val engine: PostingEngine,
    private val resolver: PostingLegResolver,
    private val reversals: JournalReversalService,
    private val boundary: PostingTransactionBoundary,
) : PostingService {
    /**
     * Refuses a source module accounting reserves for itself before anything else, then hands the
     * request to the engine with the posting-rule resolver as its leg provider.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    override fun post(command: PostFinancialFactsCommand): PostingReceipt =
        posted(command, JournalEntryType.STANDARD)

    /** [post] for a day that is over: the date is stated, and the engine admits it as it is. */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    override fun accrue(command: PostFinancialFactsCommand): PostingReceipt {
        requireNotNull(command.dates.postingDate) { "An accrual states the day it is for." }
        return posted(command, JournalEntryType.ACCRUAL)
    }

    private fun posted(
        command: PostFinancialFactsCommand,
        entryType: JournalEntryType,
    ): PostingReceipt {
        requireProductSourceModule(command)
        val facts = command.intent as PostingIntent.Facts
        return engine.post(
            LedgerPostingRequest(
                context = command.context,
                source = command.source,
                eventCode = facts.eventCode,
                entryType = entryType,
                dates = command.dates,
                narrative = command.narrative,
                correctsPostingRequestId = command.correctsPostingRequestId,
                financialFacts = facts.facts,
                productClass = facts.productClass,
                mappingSetId = facts.mappingSetId,
            ),
        ) { dates -> resolver.resolve(command.context, facts, dates.postingDate) }
    }

    /**
     * Reversal, with its own controls, through the same engine - see [JournalReversalService].
     *
     * `SUPPORTS`, and the explicit attribute is load-bearing rather than decorative. Without it the
     * class-level `@Transactional` opens a `READ COMMITTED` transaction around this method, and
     * [PostingTransactionBoundary] would then merely *join* it - dropping `SERIALIZABLE` silently
     * and shipping the exact defect this path exists to remove. `SUPPORTS` leaves the boundary as
     * the opener, and [JournalReversalService.reverse] is `MANDATORY` so that a route which somehow
     * skipped the boundary fails loudly instead of running at whatever it finds.
     */
    @Transactional(propagation = Propagation.SUPPORTS, rollbackFor = [Throwable::class])
    override fun reverse(command: ReversePostingCommand): PostingReceipt =
        boundary.execute("Reversing a journal") { reversals.reverse(command) }

    /**
     * The product-facing reversal: joins the caller's boundary transaction, exactly as [post] does.
     *
     * `MANDATORY` rather than [reverse]'s `SUPPORTS`-then-boundary, because the boundary refuses to
     * nest: inside `PostingTransactions.execute` it would throw before any reversal existed, which
     * is what made a product-driven reversal impossible to keep atomic with the product's own
     * position before #357. The isolation of the transaction it joins is still checked - by the
     * engine's snapshot guard - so a caller that skipped the boundary is refused, not downgraded.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    override fun reverseInTransaction(command: ReversePostingCommand): PostingReceipt =
        reversals.reverse(command)

    /**
     * Accounting's own postings - reversals, approved manual journals - are recorded under
     * [AccountingSourceReference.ACCOUNTING_MODULE], with keys derived from the journal or draft
     * they come from (`reversal:<journal>`, `manual-journal:<id>`). A product that claimed that
     * module could pre-claim such a key under a different fingerprint and make the only correction
     * path for a journal fail for good with `posting_request_conflict`, or forge accounting's
     * lineage on its own posting. So no caller of this port may name it (SEC-07, #357); accounting
     * itself reaches the engine directly and never passes through here.
     */
    private fun requireProductSourceModule(command: PostFinancialFactsCommand) {
        if (command.source.sourceModule == AccountingSourceReference.ACCOUNTING_MODULE) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.SOURCE_MODULE_RESERVED,
                safeDetail = "The source module is reserved for accounting's own postings.",
            )
        }
    }
}
