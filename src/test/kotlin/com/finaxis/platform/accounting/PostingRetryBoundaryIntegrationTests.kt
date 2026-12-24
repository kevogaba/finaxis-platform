package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingRetryPolicy
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.ConflictException
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The retry boundary itself, against the real beans.
 *
 * `PostingTransactionBoundary` retries and opens no transaction; `SerializablePostingTransaction`,
 * one call later, opens it. That is what lets a serialization failure raised *by `COMMIT`* (an SSI
 * pivot is cancelled during the commit attempt, not at the offending statement) reach the retry.
 *
 * The failures here are forced rather than raced. A real database cannot be made to exhaust a
 * five-attempt budget on demand — a losing posting blocks once and aborts once — so the state
 * machine is driven through the lambda, which is exactly what the lambda shape makes possible.
 * The genuine unforced `40001` is proven separately against real concurrent postings.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRetryBoundaryIntegrationTests(
    private val boundary: PostingTransactionBoundary,
) {
    @Test
    fun `an exhausted budget surfaces the named code, not the underlying failure`() {
        val attempts = AtomicInteger()

        val failure =
            assertFailsWith<ConflictException> {
                boundary.execute("Exhausting probe") {
                    attempts.incrementAndGet()
                    throw CannotAcquireLockException("forced serialization failure")
                }
            }

        assertEquals(
            PostingErrorCodes.POSTING_RETRIES_EXHAUSTED,
            failure.code,
            "the caller gets the named code, not the raw ConcurrencyFailureException",
        )
        assertEquals(
            PostingRetryPolicy.MAX_ATTEMPTS,
            attempts.get(),
            "the budget is spent exactly once over, neither short nor long",
        )
        assertTrue(
            failure.cause is CannotAcquireLockException,
            "the original failure is preserved as the cause for the logs, though never in the " +
                "RFC 9457 body; saw ${failure.cause}",
        )
    }

    @Test
    fun `a failure that clears is retried and the work runs to completion`() {
        val attempts = AtomicInteger()

        val result =
            boundary.execute("Recovering probe") {
                if (attempts.incrementAndGet() < 3) {
                    throw CannotAcquireLockException("forced, attempts 1 and 2")
                }
                "committed"
            }

        assertEquals("committed", result)
        assertEquals(3, attempts.get(), "two failures, then the work's own return value")
    }

    @Test
    fun `a deadlock is retried and an optimistic-lock conflict is not`() {
        val deadlocked = AtomicInteger()
        assertFailsWith<ConflictException> {
            boundary.execute("Deadlock probe") {
                deadlocked.incrementAndGet()
                throw PessimisticLockingFailureException(
                    "40P01",
                    RuntimeException("deadlock detected"),
                )
            }
        }
        assertEquals(
            PostingRetryPolicy.MAX_ATTEMPTS,
            deadlocked.get(),
            "40P01 is a ConcurrencyFailureException and a deadlock loser is exactly what a retry " +
                "is for",
        )

        // OptimisticLockingFailureException also extends ConcurrencyFailureException, so without
        // an explicit exclusion it would be swept into the same budget. Retrying a row-version
        // conflict is a different decision, taken by whoever owns that row.
        val optimistic = AtomicInteger()
        assertFailsWith<OptimisticLockingFailureException> {
            boundary.execute("Optimistic probe") {
                optimistic.incrementAndGet()
                throw OptimisticLockingFailureException("row version moved")
            }
        }
        assertEquals(1, optimistic.get(), "the exclusion must win over the supertype")
    }

    @Test
    fun `an accounting refusal is never retried`() {
        val attempts = AtomicInteger()

        val refusal =
            assertFailsWith<ConflictException> {
                boundary.execute("Closed-period probe") {
                    attempts.incrementAndGet()
                    throw ConflictException(
                        code = PostingErrorCodes.PERIOD_CLOSED,
                        safeDetail = "The fiscal period covering the posting date is not open.",
                    )
                }
            }

        assertEquals(PostingErrorCodes.PERIOD_CLOSED, refusal.code, "the refusal passes through")
        assertEquals(
            1,
            attempts.get(),
            "accounting's ConflictException is an ApplicationException, outside the " +
                "ConcurrencyFailureException hierarchy, so a closed period is answered at once " +
                "rather than after a second of pointless backoff",
        )
    }

    @Test
    fun `no transaction is open while the retry backs off`() {
        val activeBetweenAttempts = mutableListOf<Boolean>()
        val attempts = AtomicInteger()

        assertFailsWith<ConflictException> {
            boundary.execute("Backoff probe") {
                // Read at the TOP of each attempt: attempt 2 onwards runs after the previous
                // attempt's transaction has rolled back and after the backoff has slept. The
                // transaction must be open here (SerializablePostingTransaction opened it one call
                // in) but must NOT have survived from the previous attempt - the whole reason the
                // boundary and the transaction are separate beans is that the connection goes back
                // to the pool before the sleep. HikariCP is at its unconfigured default of ten, so
                // a backoff that pinned a connection would be an outage rather than a slowdown.
                activeBetweenAttempts +=
                    TransactionSynchronizationManager.isActualTransactionActive()
                attempts.incrementAndGet()
                throw CannotAcquireLockException("forced")
            }
        }

        assertEquals(PostingRetryPolicy.MAX_ATTEMPTS, activeBetweenAttempts.size)
        assertTrue(
            activeBetweenAttempts.all { it },
            "every attempt runs inside its own transaction, opened afresh by " +
                "SerializablePostingTransaction; saw $activeBetweenAttempts",
        )
        assertNull(
            TransactionSynchronizationManager.getCurrentTransactionName(),
            "and none of them outlives the boundary",
        )
    }

    @Test
    fun `the boundary refuses to run inside a transaction it did not open`() {
        // Nesting would drop SERIALIZABLE silently - Spring does not validate an existing
        // transaction against a joiner's attributes - and would leave the retry inside the
        // transaction it is meant to retry, where re-running only earns 25P02 against a connection
        // the failure has already doomed.
        val failure =
            assertFailsWith<IllegalStateException> {
                boundary.execute("Outer") {
                    boundary.execute("Nested") { "unreachable" }
                }
            }
        assertTrue(
            failure.message.orEmpty().contains("must own its transaction"),
            "the refusal must name the contract it is enforcing; saw ${failure.message}",
        )
    }

    @Test
    fun `the translations of SQLSTATE 40001 and 40P01 are covered by the retry type`() {
        // The retry names ConcurrencyFailureException rather than either concrete class, because
        // one SQLSTATE arrives as two unrelated Spring types depending on WHERE it is raised: a
        // statement-level 40001 through jOOQ's SQLErrorCodeSQLExceptionTranslator, and a
        // commit-time 40001 through JdbcTransactionManager, which in Spring 7 falls through to
        // SQLStateSQLExceptionTranslator. Pinning the hierarchy here means a Spring upgrade that
        // changes either translator breaks a named test rather than silently stopping the retry.
        assertTrue(
            ConcurrencyFailureException::class.java
                .isAssignableFrom(CannotAcquireLockException::class.java),
            "the commit-time translation must be retryable",
        )
        // Spring has deprecated the concrete classes it picks for 40001 and 40P01, so the test
        // asks the translator jOOQ uses what it yields rather than naming either class.
        val translator = SQLErrorCodeSQLExceptionTranslator("PostgreSQL")
        listOf("40001", "40P01").forEach { sqlState ->
            assertIs<ConcurrencyFailureException>(
                translator.translate("probe", null, SQLException("forced", sqlState)),
                "SQLSTATE $sqlState must translate to a retryable type",
            )
        }
        assertTrue(
            ConcurrencyFailureException::class.java
                .isAssignableFrom(OptimisticLockingFailureException::class.java),
            "and this one must be a supertype match too, which is precisely why the " +
                "policy has to exclude it by name",
        )
    }
}
