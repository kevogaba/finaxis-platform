package com.finaxis.platform.accounting.application.posting

import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import org.springframework.stereotype.Service

/**
 * One unit of work that ends in a posting: a product module's own mutation and the journal it
 * produces, as a single replayable block.
 *
 * Deliberately not `() -> PostingReceipt`. Kotlin compiles a function type to
 * `kotlin.jvm.functions.Function0<? extends PostingReceipt>`, and every generic argument on an
 * exposed accounting type is one more thing Spring Modulith's observability interceptor has to
 * resolve when it renders the method signature. A named interface with no type parameters at all
 * cannot be resolved wrongly. Kotlin's SAM conversion means a caller still writes a trailing
 * lambda and never names this type.
 */
fun interface PostingUnitOfWork {
    /** Performs the mutation and the posting, returning the journal's receipt. */
    fun execute(): PostingReceipt
}

/**
 * The contract a product module enters accounting's write path through.
 *
 * ```
 * postingTransactions.execute("Disbursing a loan") {
 *     loans.disburse(command)
 *     postingService.post(command.toPostingCommand())
 * }
 * ```
 *
 * Both the product's own mutation and the journal run in the one `SERIALIZABLE` transaction this
 * opens, so they commit or roll back together (`INV-12`), and - once the retry lands in the branch
 * that follows - a serialization failure re-runs *both*, which is what PostgreSQL prescribes.
 * A facade that retried only the posting would re-run one third of a unit of work whose other two
 * thirds had already rolled back.
 *
 * **Everything inside the lambda must be replayable.** No `REQUIRES_NEW`, no JobRunr enqueue, no
 * broker publish, no `registerSynchronization`: a retry runs the lambda again from the top, and any
 * effect that escaped the rolled-back transaction then happens twice. Externalized domain events
 * are safe, because they go to the outbox and roll back with everything else.
 *
 * **A client retry is a second unit of work, not a rerun of the first, and the product's mutation
 * must be conditional for it.** A lost response, a JobRunr retry or an outbox redelivery runs this
 * lambda again in a new transaction after the first one committed. The posting is exactly-once on
 * its own - the claim on the source reference turns it into a replay - but the product's own
 * mutation is not, and an unconditional one moves the sub-ledger twice for one journal. So a
 * product mutation is conditional either on its **own durable source reference** (an insert keyed
 * by it, which finds the row already there), or on the receipt:
 *
 * ```
 * postingTransactions.execute("Recording a deposit") {
 *     postingService.post(command.toPostingCommand()).also { receipt ->
 *         if (!receipt.replayed) deposits.apply(command)
 *     }
 * }
 * ```
 *
 * `FinancialTransactionAtomicityFixture.assertDuplicateAppliesOnce` is the test every product
 * module inherits for this (#357).
 *
 * **Any throwable rolls the unit of work back**, a checked exception included: the transaction is
 * declared `rollbackFor = [Throwable::class]`, because Spring's default would commit on a checked
 * exception, and Kotlin lets a lambda throw one undeclared.
 *
 * This type exists separately from [PostingTransactionBoundary], which holds the actual logic,
 * for one concrete reason. Accounting's write paths return several different things - a
 * [PostingReceipt] here, a manual-journal approval elsewhere - so the internal boundary is generic.
 * A generic method may not appear on a type this module exposes: Spring Modulith advises every
 * exposed type and renders the invoked signature, and rendering an unresolvable type variable
 * throws `NullPointerException` inside the interceptor before any application code runs. So the
 * generic seam stays internal and this, the only shape a product module needs, names its types.
 * `AccountingBoundaryRuleTests` fails the build if a type variable reappears on an exposed type.
 */
@Service
class PostingTransactions(
    private val boundary: PostingTransactionBoundary,
) {
    /**
     * Runs [work] in one `SERIALIZABLE` transaction. [operation] names it in refusals and logs.
     *
     * Refuses to run at all when a transaction is already open, because joining one would drop the
     * declared isolation silently and would leave the retry sitting inside the transaction it is
     * meant to retry. See [PostingTransactionBoundary.execute].
     */
    fun execute(
        operation: String,
        work: PostingUnitOfWork,
    ): PostingReceipt = boundary.execute(operation) { work.execute() }

    /**
     * Runs [work], which may post any number of times or not at all, as [execute] does. It answers
     * nothing, so its caller keeps what it needs.
     */
    fun run(
        operation: String,
        work: Runnable,
    ) {
        boundary.execute(operation) { work.run() }
    }
}
