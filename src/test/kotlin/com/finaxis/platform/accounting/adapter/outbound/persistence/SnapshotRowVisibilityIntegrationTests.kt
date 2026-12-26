package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.persistence.SnapshotRowVisibility
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The stale-cursor visibility test is correct at every transaction-id epoch (BAL-05, RUL-15).
 *
 * The defect cannot be seen on a young cluster, which is why no earlier test caught it: `xmin` is a
 * 32-bit id, the snapshot a cursor carries is 64-bit, and a `xmin::text::xid8` cast gives the row
 * epoch 0. Once the cluster has used 2^32 transaction ids every row then reads as older than the
 * snapshot and is reported visible, so a line recorded behind the cursor is never flagged.
 *
 * The shared test database sits at epoch 0 and cannot be moved, so the epoch is **simulated**,
 * which is exact: a cluster at epoch `k` is a cluster at epoch 0 with every 64-bit id shifted up by
 * `k * 2^32` and every 32-bit `xmin` unchanged. The scenario runs on real rows with real
 * transactions, and the token and the live "next id" are shifted by `k * 2^32`. The previous
 * expression is kept in this file as a **negative control**, so the simulation is shown to
 * reproduce the defect rather than assumed to: it flags the right rows at epoch 0 and none at epoch
 * 1. The same defect was also reproduced on PostgreSQL 18.4 with `pg_resetwal -e`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SnapshotRowVisibilityIntegrationTests(
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val repeatableRead =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    @Test
    fun `a 32-bit xmin is widened to the id it had in the epoch the cluster is in`() {
        val cases =
            listOf(
                // epoch 0: the id is the xmin itself
                Widening(next = 800L, xmin = 700L, expected = 700L),
                // epoch 1: an id of this epoch, and one that belongs to the previous epoch because
                // its 32-bit value is above where the counter has got to
                Widening(next = EPOCH + 800, xmin = 700L, expected = EPOCH + 700),
                Widening(next = EPOCH + 800, xmin = 900L, expected = 900L),
                // the wrap itself: ids of epoch 1 still carry values near 2^32 after the counter
                // has rolled into epoch 2
                Widening(next = 2 * EPOCH + 5, xmin = EPOCH - 1, expected = 2 * EPOCH - 1),
                Widening(next = 2 * EPOCH + 5, xmin = 3L, expected = 2 * EPOCH + 3),
                Widening(next = 5 * EPOCH + 5, xmin = 4L, expected = 5 * EPOCH + 4),
                // epoch 0 with an xmin at or above the next id (the checking transaction's own):
                // returned as it is, never driven negative
                Widening(next = 10L, xmin = EPOCH - 1, expected = EPOCH - 1),
            )

        cases.forEach { case ->
            val widened =
                dsl.fetchValue(
                    SnapshotRowVisibility.widened(
                        xmin = DSL.field("CAST(? AS numeric)", BigDecimal::class.java, case.xmin),
                        nextXid =
                            DSL.field(
                                "CAST(? AS numeric)",
                                BigDecimal::class.java,
                                case.next,
                            ),
                    ),
                )
            assertEquals(
                0,
                BigDecimal(case.expected).compareTo(widened),
                "xmin ${case.xmin} with next id ${case.next} must widen to ${case.expected}, " +
                    "got $widened",
            )
        }
    }

    @Test
    fun `rows the snapshot had not seen are flagged at every epoch, and the old cast fails open`() {
        val tenant = fixture.createTenant("snapshot-visibility")
        val before = line(tenant)
        val walk = mintTokenWithStraggler(tenant)
        val after = line(tenant)
        val expected = setOf(walk.straggler, after)

        listOf(0L, 1L, 2L, FAR_EPOCH).forEach { epoch ->
            assertEquals(
                expected,
                flaggedBy(tenant, epoch, walk.token, legacy = false),
                "at epoch $epoch the rows committed after the snapshot - one of them by a " +
                    "transaction already running when it was minted - are flagged, and the row " +
                    "visible in it ($before) is not",
            )
        }

        // The negative control: the expression this replaces. Right at epoch 0, blind from epoch 1.
        listOf(0L to expected, 1L to emptySet(), 2L to emptySet<UUID>()).forEach { (epoch, flags) ->
            assertEquals(
                flags,
                flaggedBy(tenant, epoch, walk.token, legacy = true),
                "the previous expression flags nothing once the epoch is above 0: that is the " +
                    "defect, and what makes the simulation above a faithful one",
            )
        }
    }

    /** A walk's snapshot token, and the line a transaction that was open at that moment wrote. */
    private class Walk(
        val token: String,
        val straggler: UUID,
    )

    /**
     * Mints a snapshot token while a transaction that already holds its id is still open, then lets
     * that transaction commit a line: the case an id-ordered watermark cannot see, and the one that
     * lands in the snapshot's list of transactions still running.
     */
    private fun mintTokenWithStraggler(tenant: JournalSchemaFixture.Tenant): Walk {
        val started = CountDownLatch(1)
        val minted = CountDownLatch(1)
        lateinit var token: String
        lateinit var straggler: UUID
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val writer =
                executor.submit {
                    straggler =
                        TransactionTemplate(transactionManager).execute {
                            dsl.fetchValue(DSL.field("txid_current()", Long::class.java))
                            started.countDown()
                            assertTrue(minted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                            line(tenant).also {
                                // Under the id taken before the token, not a savepoint's later one.
                                assertEquals(
                                    2,
                                    fixture.linesWrittenByTopLevelTransaction(
                                        tenant.organisationId,
                                    ),
                                )
                            }
                        }
                }
            assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            token = repeatableRead.execute { dsl.fetchValue(SNAPSHOT_TEXT) }!!
            minted.countDown()
            writer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        return Walk(token, straggler)
    }

    /**
     * The lines of [tenant] the visibility test flags against [token] in a cluster [epoch] epochs
     * on: by [SnapshotRowVisibility], or with [legacy] by the text cast it replaced.
     */
    private fun flaggedBy(
        tenant: JournalSchemaFixture.Tenant,
        epoch: Long,
        token: String,
        legacy: Boolean,
    ): Set<UUID> {
        val shift = BigDecimal(epoch).multiply(BigDecimal(EPOCH))
        val condition =
            if (legacy) {
                DSL.condition(
                    "NOT pg_visible_in_snapshot(xmin::text::xid8, ?::pg_snapshot)",
                    shifted(token, epoch),
                )
            } else {
                SnapshotRowVisibility.notVisibleIn(
                    recordedThrough = shifted(token, epoch),
                    nextXid = SnapshotRowVisibility.LIVE_NEXT_XID.add(shift),
                )
            }
        return repeatableRead.execute {
            dsl
                .select(JOURNAL_LINE.ID)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
                // The debit line of each journal: its credit line shares the transaction, and so
                // the xid, and would only repeat it.
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(tenant.debitAccountId))
                .and(condition)
                .fetch(JOURNAL_LINE.ID)
                .filterNotNull()
                .toSet()
        }
    }

    @Test
    fun `no production query compares xmin with a snapshot through a text cast`() {
        val root = File(PRODUCTION_SOURCE_ROOT)
        assertTrue(root.isDirectory, "production source root is not at $root from ${File(".")}")
        val sources =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension in setOf("kt", "java", "sql") }
                .toList()
        // A scan of nothing proves nothing: from the wrong working directory the walk is empty
        // and the assertion below would pass for the wrong reason.
        assertTrue(
            sources.size >= MIN_PRODUCTION_SOURCE_FILES,
            "expected at least $MIN_PRODUCTION_SOURCE_FILES files under $root, found " +
                "${sources.size}",
        )

        val offenders = sources.filter { usesTextCastedXmin(it.readText()) }.map { it.path }

        assertEquals(
            emptyList(),
            offenders,
            "xmin::text::xid8 drops the 64-bit epoch and fails open once the cluster has used " +
                "2^32 transaction ids; compare through SnapshotRowVisibility instead",
        )
    }

    @Test
    fun `the text-cast guard recognises the cast however it is spaced`() {
        // The control: no production file contains the cast, so without this the guard above could
        // be a matcher that matches nothing.
        assertTrue(usesTextCastedXmin("where xmin::text::xid8 < :bound"))
        assertTrue(usesTextCastedXmin("where  xmin :: text\n  :: xid8 < 1"))
        assertFalse(usesTextCastedXmin("where xmin::xid < :bound"))
    }

    private fun usesTextCastedXmin(source: String): Boolean =
        "xmin::text::xid8" in source.replace(Regex("\\s+"), "")

    /**
     * One balanced journal in its own transaction, so each has an xid of its own; returns its
     * debit line, which stands for the journal in [flaggedBy]. Header and lines together, as `V46`
     * requires; inside a caller's transaction it joins it, with no savepoint.
     */
    private fun line(tenant: JournalSchemaFixture.Tenant): UUID =
        fixture.inCallerTransactionOrNew { journal ->
            val journalId =
                journal.insertJournalEntry(
                    tenant,
                    businessDate = DAY,
                    postingDate = DAY,
                )
            val debit = journal.insertJournalLine(tenant, journalId, postingDate = DAY)
            journal.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                postingDate = DAY,
            )
            debit
        }

    /**
     * [token] as it would read in a cluster [epoch] epochs further on: every id in it, the two
     * bounds and each running transaction, moved up by `epoch * 2^32`.
     */
    private fun shifted(
        token: String,
        epoch: Long,
    ): String {
        val (xmin, xmax, running) = token.split(":", limit = 3)
        val shift = BigDecimal(epoch).multiply(BigDecimal(EPOCH))

        fun up(id: String) = BigDecimal(id).add(shift).toPlainString()
        val list = running.split(",").filter { it.isNotBlank() }.joinToString(",") { up(it) }
        return "${up(xmin)}:${up(xmax)}:$list"
    }

    private data class Widening(
        val next: Long,
        val xmin: Long,
        val expected: Long,
    )

    private companion object {
        const val EPOCH = 4_294_967_296L
        const val FAR_EPOCH = 1_000_000L
        const val TIMEOUT_SECONDS = 10L
        const val PRODUCTION_SOURCE_ROOT = "src/main"
        const val MIN_PRODUCTION_SOURCE_FILES = 300
        val DAY: LocalDate = LocalDate.of(2026, 8, 10)
        val SNAPSHOT_TEXT = DSL.field("pg_current_snapshot()::text", String::class.java)
    }
}
