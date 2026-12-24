package com.finaxis.platform.member.adapter.inbound.web

import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse

private const val WAIT_SECONDS = 20L

/**
 * Proves that [write], an `UPDATE` of [table] on another connection, waits for the transaction that
 * ran [act] and goes through once it commits. A [write] that does not wait fails the assertion.
 */
internal fun <T> assertHeldUntilCommit(
    transactions: TransactionTemplate,
    dsl: DSLContext,
    table: String,
    act: () -> T,
    write: () -> Unit,
): T {
    val held = CountDownLatch(1)
    val release = CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(2)
    try {
        val acting =
            pool.submit<T> {
                transactions.execute {
                    val taken = act()
                    held.countDown()
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    taken
                }
            }
        held.await(WAIT_SECONDS, TimeUnit.SECONDS)
        val writing = pool.submit { write() }
        await().atMost(Duration.ofSeconds(WAIT_SECONDS)).until {
            writing.isDone ||
                dsl
                    .fetch(
                        "SELECT 1 FROM pg_catalog.pg_stat_activity " +
                            "WHERE datname = pg_catalog.current_database() " +
                            "AND wait_event_type = 'Lock' AND query ILIKE ?",
                        "update%$table%",
                    ).isNotEmpty
        }
        assertFalse(writing.isDone, "The update of $table did not wait for the act")
        release.countDown()
        val taken = acting.get(WAIT_SECONDS, TimeUnit.SECONDS)
        writing.get(WAIT_SECONDS, TimeUnit.SECONDS)
        return taken
    } finally {
        release.countDown()
        pool.shutdownNow()
    }
}
