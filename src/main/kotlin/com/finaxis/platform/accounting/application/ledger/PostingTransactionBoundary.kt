package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.TransactionOutcome
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import org.springframework.core.retry.RetryException
import org.springframework.core.retry.RetryTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * The transaction boundary every accounting write commits in, and the only place a serialization
 * failure is retried.
 *
 * **Module-internal, and that placement is load-bearing.** A product module does not reach this
 * class; it reaches
 * [com.finaxis.platform.accounting.application.posting.PostingTransactions], the generics-free
 * contract in accounting's `@NamedInterface` package, which delegates here. The split is not
 * ceremony. Spring Modulith advises every type a module *exposes* with `ModuleEntryInterceptor`,
 * which renders the invoked method's signature for its observation name - and
 * `DefaultObservedModule.render` calls `FormattableType.of(resolvableType.resolve())`, where
 * `resolve()` returns `null` for an unresolvable type variable. A generic method on an exposed
 * bean therefore dies with `NullPointerException: Cannot invoke "java.lang.Class.getTypeName()"
 * because "type" is null` on the first call, before any application code runs. That is a defect in
 * Spring Modulith 2.1.0 rather than in this method, but the way to not ship it is for the generic
 * signature to live where nothing renders it. `AccountingBoundaryRuleTests` fails the build if a
 * type variable reappears on an exposed accounting type.
 *
 * **A serialization failure re-runs the whole unit of work, up to [PostingRetryPolicy.MAX_ATTEMPTS]
 * times.** That is not a safety net bolted onto an unlikely event: at `SERIALIZABLE` every posting
 * in a tenant updates that tenant's single gapless `reference_sequence` row, so any two overlapping
 * same-tenant postings produce one winner and one `40001`, measured. Retrying is how the loser
 * makes progress, because a retry opens a *new* transaction and therefore takes a fresh snapshot
 * that includes the winner's commit - and no amount of in-transaction lock ordering substitutes for
 * that, since any lock that makes the loser wait is acquired after its snapshot is already fixed.
 * Once the budget is spent the request is given back as
 * [PostingErrorCodes.POSTING_RETRIES_EXHAUSTED] rather than as a raw data-access exception.
 *
 * One consequence worth stating because an auditor will meet it: a backdated posting records its
 * `journal.post_prior_period` authority independently of the transaction, so that the record
 * survives a rollback that happens after the gate. A retried backdated posting therefore leaves up
 * to [PostingRetryPolicy.MAX_ATTEMPTS] such rows, each of them true - every attempt did locate,
 * lock and validate the period, and authority was exercised on each. A query counting exercises of
 * that authority must group rather than count rows, and the key is the source reference the
 * metadata carries: actor, tenant, `sourceModule` and `sourceReference`. Not the fiscal period with
 * the posting date - one operator backdating a batch of corrections into one period on one date
 * wears a single such tuple, so grouping there would merge authorities that are genuinely separate.
 * See [com.finaxis.platform.accounting.application.PostingPeriodResolver], which writes the row and
 * carries the full argument.
 *
 * Accounting's own write paths enter here directly. A product module enters through
 * [com.finaxis.platform.accounting.application.posting.PostingTransactions], wrapping its own
 * mutation and the posting in one lambda:
 *
 * ```
 * postingTransactions.execute("Disbursing a loan") {
 *     loans.disburse(command)
 *     postingService.post(command.toPostingCommand())
 * }
 * ```
 *
 * Both run in the single transaction this boundary opened, so the source mutation, the product
 * sub-ledger effect and the journal commit or roll back together (`INV-12`), and a retry re-runs
 * *both* - which is what PostgreSQL prescribes for a serialization failure, and the reason the
 * boundary is lambda-shaped rather than a facade the posting hides behind. A facade that retried
 * only the posting would re-run one third of a unit of work whose other two thirds had already
 * rolled back.
 *
 * **Everything inside the lambda must be replayable.** No `REQUIRES_NEW`, no JobRunr enqueue, no
 * broker publish, no `registerSynchronization`: a retry runs the lambda again from the top, and any
 * effect that escaped the rolled-back transaction then happens twice. Externalized domain events
 * are safe because they go to the outbox, which rolls back with everything else.
 *
 * **This class carries no transaction advice, deliberately.** The transaction is opened one call
 * later, on a different bean ([SerializablePostingTransaction]), so the retry here is outside the
 * transaction interceptor. That matters because a serialization failure can be raised by
 * `COMMIT` itself - PostgreSQL cancels a transaction identified as an SSI pivot during the commit
 * attempt - and a commit-time exception is thrown *by* the transaction interceptor, so only
 * strictly outer code can see it. It never reaches jOOQ's `ExecuteListener` either, so no
 * statement-level translator will ever see it. The separation also means the transaction has
 * committed or rolled back, and its pooled connection has been returned, before any backoff sleeps.
 */
@Service
class PostingTransactionBoundary(
    private val transaction: SerializablePostingTransaction,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    private val retry = RetryTemplate(PostingRetryPolicy.POLICY)

    /**
     * Runs [work] in one `SERIALIZABLE` transaction. [operation] names it in refusals and logs.
     *
     * Refuses to run at all when a transaction is already open. Joining one would drop the declared
     * isolation silently - Spring does not validate an existing transaction against the joiner's
     * attributes - and would leave the retry sitting *inside* the transaction it is supposed to
     * retry, where re-running the work only produces `25P02` against a connection the failure has
     * already doomed. Failing loudly on a wiring defect beats degrading quietly into one.
     *
     * **`ConcurrencyFailureException`, not either concrete class.** One SQLSTATE arrives here as
     * two unrelated Spring classes. A statement-level `40001` is translated by jOOQ's execute
     * listener through `SQLErrorCodeSQLExceptionTranslator("PostgreSQL")` into Spring's
     * serialization-failure class (deprecated in Spring 7, still what that translator yields); a
     * `40001` raised by `COMMIT` never reaches jOOQ at all and is translated by
     * `JdbcTransactionManager`, which in Spring 7 defaults to `SQLExceptionSubclassTranslator`
     * absent a user `sql-error-codes.xml` - this repository has none - whose `instanceof` chain
     * misses pgjdbc's `PSQLException` and falls through to `SQLStateSQLExceptionTranslator`,
     * yielding `CannotAcquireLockException`. Naming the jOOQ class alone would silently never
     * retry an SSI pivot, the case the design exists for. `ConcurrencyFailureException` covers
     * both, and `40P01` deadlocks too. `OptimisticLockingFailureException` extends it too and is
     * excluded: retrying a row-version conflict is a different decision, taken by whoever owns
     * that row. Accounting's own [ConflictException] is outside this hierarchy, so
     * `accounting.fiscal_period_closed` propagates un-retried on the first attempt, as it should.
     *
     * [PostingRetryPolicy] carries the budget and the reasoning behind it. Once it is spent the
     * caller gets [PostingErrorCodes.POSTING_RETRIES_EXHAUSTED], with the last failure as the cause
     * for the logs; every other failure is thrown exactly as it was.
     */
    fun <T : Any> execute(
        operation: String,
        work: () -> T,
    ): T =
        try {
            retry.execute { attempt(operation, work) }
        } catch (ex: RetryException) {
            throw giveUp(operation, ex)
        }

    private fun <T : Any> attempt(
        operation: String,
        work: () -> T,
    ): T {
        // Every run of this body is one attempt, so a retry after a serialization failure counts
        // again while only the run that commits counts COMMITTED (ADR 0052, decision 1).
        telemetry.transaction(TransactionOutcome.ATTEMPT)
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "$operation must own its transaction so a serialization failure can be retried by " +
                "re-running it; entering it from inside one makes the retry impossible."
        }
        val committed = transaction.run(work)
        // Reached only when run returned, which the transaction proxy does after the commit; a
        // commit-time failure throws out of run and is never counted as committed.
        telemetry.transaction(TransactionOutcome.COMMITTED)
        return committed
    }

    private fun giveUp(
        operation: String,
        ended: RetryException,
    ): Throwable {
        val failure = ended.cause
        telemetry.transaction(outcomeOf(failure))
        if (!PostingRetryPolicy.isLostRace(failure)) return failure
        return ConflictException(
            code = PostingErrorCodes.POSTING_RETRIES_EXHAUSTED,
            safeDetail = "$operation lost a serialization race on every attempt; retry it.",
            cause = failure,
        )
    }

    /**
     * How a call that did not commit is counted: a lost race here means the budget is spent. The
     * failure's message is never read (ADR 0052, decision 9).
     */
    private fun outcomeOf(failure: Throwable): TransactionOutcome =
        when {
            PostingRetryPolicy.isLostRace(failure) -> TransactionOutcome.RETRIES_EXHAUSTED
            failure is ApplicationException -> TransactionOutcome.REFUSED
            else -> TransactionOutcome.ERROR
        }
}
