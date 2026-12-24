package com.finaxis.platform.accounting.application.ledger

import org.springframework.core.retry.RetryPolicy
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.dao.OptimisticLockingFailureException
import java.time.Duration

/**
 * The retry budget a posting spends on serialization failures before it gives the request back.
 *
 * **These numbers are sized by argument, not by measurement.** No throughput or abort-rate figure
 * has been taken against this path; measurement is deferred to the posting throughput issue
 * (`#119`), which owns revising them. What follows is the reasoning they rest on, so that a later
 * change has something to argue with rather than three bare literals.
 *
 * **Jitter, not backoff, is the mechanism here.** The dominant source of `40001` on this path is
 * not a rare anomaly: every posting in a tenant updates that tenant's single gapless
 * `reference_sequence` row, so at `SERIALIZABLE` any two overlapping same-tenant postings produce
 * one winner and one abort, measured, whether or not they touch the same accounts or period. The
 * losers are therefore correlated - they were all waiting on one row and are released together -
 * and a fixed or purely exponential backoff would march them into the next collision in lockstep.
 * The wait is therefore uniformly random between [MIN_BACKOFF_MILLIS] and [MAX_BACKOFF_MILLIS] and
 * never grows, which spreads a burst across the interval instead of preserving its shape.
 *
 * **Five attempts because the counter is a real ceiling, not because five is lucky.** Retrying past
 * the point where a tenant's arrival rate exceeds what gapless numbering can absorb does not find
 * capacity that is not there; it converts a capacity problem into held request threads. A bounded
 * budget turns that into a fast, named `409` - `accounting.posting_retries_exhausted` - that an
 * operator can alert on and read as a capacity signal.
 *
 * **The bound is far inside the idempotency window, deliberately.** Five attempts at up to
 * [MAX_BACKOFF_MILLIS] sleep for under a second in the worst case, against an
 * `IdempotencyProperties.inProgressTimeout` of five minutes. A retrying request can therefore never
 * be slow enough for `reacquireIfStale` to treat its own in-flight claim as abandoned and hand the
 * `Idempotency-Key` to someone else. Raising these numbers by orders of magnitude would reopen
 * that question.
 */
object PostingRetryPolicy {
    /** Five attempts: the original and four retries. */
    const val MAX_ATTEMPTS = 5

    /** The shortest backoff between attempts, in milliseconds. */
    const val MIN_BACKOFF_MILLIS = 20L

    /** The longest backoff between attempts, in milliseconds. */
    const val MAX_BACKOFF_MILLIS = 250L

    /** What is retried, how often, and how long a loser waits first. */
    val POLICY: RetryPolicy =
        RetryPolicy
            .builder()
            .predicate(::isLostRace)
            .maxRetries(MAX_ATTEMPTS - 1L)
            .delay(Duration.ofMillis(MIN_BACKOFF_MILLIS))
            .jitter(Duration.ofMillis(MAX_BACKOFF_MILLIS - MIN_BACKOFF_MILLIS))
            .maxDelay(Duration.ofMillis(MAX_BACKOFF_MILLIS))
            .build()

    /**
     * Whether [failure] itself is a serialization failure or a deadlock. Its cause does not count
     * (`RetryPolicy`'s `includes` would match it), because a refusal may carry one, and neither
     * does a row-version conflict, which is for whoever owns that row.
     */
    fun isLostRace(failure: Throwable): Boolean =
        failure is ConcurrencyFailureException && failure !is OptimisticLockingFailureException
}
