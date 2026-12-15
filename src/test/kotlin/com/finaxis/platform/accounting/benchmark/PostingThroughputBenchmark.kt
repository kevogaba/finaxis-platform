package com.finaxis.platform.accounting.benchmark

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingRetryPolicy
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.zaxxer.hikari.HikariDataSource
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestPropertySource
import java.io.File
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals

/**
 * The posting-throughput harness of #119, Part 1: real postings through
 * [PostingTransactionBoundary] and the [PostingEngine], against real PostgreSQL, at real
 * concurrency, so the numbers include the `SERIALIZABLE` transaction, the retry loop, every lock
 * the engine takes and every trigger.
 *
 * **Not part of `test`, `check` or `qualityGate`.** Tagged `benchmark`, which `tasks.test`
 * excludes; `./gradlew postingBenchmark` runs it alone, so the suite's shared PostgreSQL server is
 * this harness's alone for the run. How to run it and read it is in
 * `docs/development/posting-benchmark.md`.
 *
 * Postings go through the engine with explicit legs, as accounting's own callers post, rather than
 * through `PostingService.post`, whose rule resolution would need a posting rule of every leg count
 * in the matrix: resolution is one indexed read plus CPU, which the JMH half of #119 measures.
 *
 * A **variant** is a database change the matrix is repeated under (a candidate trigger, an index):
 * `src/test/resources/benchmark/variants/<name>/install.sql` is run as the schema owner before the
 * variant's cells and `remove.sql` after them. `baseline` changes nothing.
 */
@Tag("benchmark")
@TestPropertySource(
    properties = [
        "spring.datasource.hikari.maximum-pool-size=\${benchmark.pool-size:10}",
        // Provisioning tenants leaves outbox records no broker here will take; polling them
        // every two seconds would add transactions, and failures, to every cell's counters.
        "namastack.outbox.polling.fixed.interval=1h",
    ],
)
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingThroughputBenchmark(
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val dataSource: DataSource,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fixture = PostingTenantFixture(dsl, organisationProvisioningService, engine, MAKER)
    private val schema = JournalSchemaFixture(dsl)
    private val plan = PostingBenchmarkPlan.fromSystemProperties()
    private val tenants = mutableListOf<PostingTenantFixture.Tenant>()
    private val accounts = mutableMapOf<AccountKey, UUID>()
    private lateinit var warmedAt: OffsetDateTime

    @Test
    fun `measures posting throughput across the matrix`() {
        val warmup = warmUp()
        val variantStarts = linkedMapOf<String, Map<String, Any?>>()
        val results =
            plan.cells().groupBy(BenchmarkCell::variant).entries.flatMapIndexed { index, entry ->
                if (index > 0) restoreWarmState()
                variantStarts[entry.key] = tableRows()
                withVariant(entry.key) { entry.value.map(::measure) }
            }
        val report =
            linkedMapOf(
                "generated_at" to OffsetDateTime.now().toString(),
                "environment" to environment(),
                "plan" to plan,
                "warmup" to warmup,
                "variant_starts" to variantStarts,
                "cells" to results,
                "storage_after" to storage(),
            )
        write(report)
        println(table(results))
    }

    /**
     * Postings on a tenant of their own at concurrency 1, discarded: the JIT is cold before them.
     * They also give the ledger tables rows, and `ANALYZE` then gives the planner statistics, so a
     * cell is not planned against empty tables: on a near-empty `journal_line` the planner prefers
     * a sequential scan, and at `SERIALIZABLE` a sequential scan takes a relation-wide predicate
     * lock that makes every concurrent posting a conflict, other tenants' included. The row counts
     * the cells start from are in the report, because plans, and so conflicts, depend on them.
     */
    private fun warmUp(): Map<String, Any> {
        val started = System.nanoTime()
        if (plan.warmupPostings > 0) {
            val tenant = fixture.provisionTenant("bench-warmup")
            val legs = legsFor(tenant, 0, plan.warmupLegs)
            repeat(plan.warmupPostings) { post(tenant, legs) }
        }
        database.ownerDsl.execute(
            "ANALYZE " + PostgresCounters.TABLES.joinToString { "public.$it" },
        )
        warmedAt =
            dsl.fetchValue(DSL.field("pg_catalog.clock_timestamp()", OffsetDateTime::class.java))!!
        return linkedMapOf(
            "postings" to plan.warmupPostings,
            "legs" to plan.warmupLegs,
            "elapsed_millis" to (System.nanoTime() - started) / NANOS_PER_MILLI,
            "table_rows" to tableRows(),
        )
    }

    /**
     * Puts the ledger back as the warm-up left it, before every variant after the first.
     *
     * Without it a later variant would run against every journal the earlier ones wrote. Its
     * cells would then see bigger tables and other planner statistics, and so other plans and
     * other `SERIALIZABLE` conflicts, and the comparison would measure the order as much as the
     * variant. The journals, lines and posting requests written since the warm-up are deleted as
     * the owner (the application role cannot delete them), then `VACUUM ANALYZE` reclaims them
     * and refreshes the statistics. Tenants, accounts and their counters are kept, so the same
     * workers post to the same accounts. `variant_starts` in the report records the row counts
     * each variant began from.
     */
    private fun restoreWarmState() {
        database.ownerDsl.transaction { configuration ->
            // Children first: a line names its journal, a journal its posting request.
            listOf("journal_line", "journal_entry", "posting_request").forEach { table ->
                configuration
                    .dsl()
                    .deleteFrom(DSL.table(DSL.name("public", table)))
                    .where(
                        DSL.field(DSL.name("created_at"), OffsetDateTime::class.java).gt(warmedAt),
                    ).execute()
            }
        }
        database.ownerDsl.execute(
            "VACUUM ANALYZE " + PostgresCounters.TABLES.joinToString { "public.$it" },
        )
    }

    private fun tableRows(): Map<String, Any?> =
        PostgresCounters.TABLES.associateWith { table ->
            dsl.fetchValue("SELECT pg_catalog.count(*) FROM public.$table")
        }

    private fun <T> withVariant(
        variant: String,
        block: () -> T,
    ): T {
        if (variant == PostingBenchmarkPlan.BASELINE) return block()
        database.ownerDsl.execute(variantSql(variant, "install"))
        try {
            return block()
        } finally {
            database.ownerDsl.execute(variantSql(variant, "remove"))
        }
    }

    private fun variantSql(
        variant: String,
        step: String,
    ): String {
        val path = "/benchmark/variants/$variant/$step.sql"
        return requireNotNull(javaClass.getResource(path)) { "no $path on the test classpath" }
            .readText()
    }

    private fun measure(cell: BenchmarkCell): CellResult {
        val workers = (0 until cell.concurrency).map { worker -> prepareWorker(cell, worker) }
        val journalsBefore = journalCount(workers)
        val outcomes = ConcurrentLinkedQueue<PostingOutcome>()
        val remaining = AtomicInteger(plan.postingsPerCell)
        // Preparing the workers can provision tenants, whose writes (their `reference_sequence`
        // rows among them) other backends publish to the statistics up to a second later. Read
        // before that, they would land in this cell's delta, so the "before" read waits as the
        // "after" one does.
        Thread.sleep(STATISTICS_FLUSH_MILLIS)
        val counters = database.ownerDataSource.connection.use(PostgresCounters::read)
        val sampler = LockWaitSampler(database.ownerDataSource, plan.samplerIntervalMillis).start()
        val started = System.nanoTime()
        sampler.use {
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                workers
                    .map { work ->
                        executor.submit {
                            while (remaining.getAndDecrement() > 0) outcomes += timedPost(work)
                        }
                    }
                    // get() rethrows what a worker threw: a failure other than an exhausted
                    // budget is a harness or engine defect, never a data point.
                    .forEach { it.get(CELL_TIMEOUT_MINUTES, TimeUnit.MINUTES) }
            }
        }
        val elapsedNanos = System.nanoTime() - started
        val locks = sampler.stop()
        Thread.sleep(STATISTICS_FLUSH_MILLIS)
        val delta =
            database.ownerDataSource.connection
                .use(PostgresCounters::read)
                .minus(counters)
        val posted = outcomes.count { it.posted }
        // Every success is one journal and nothing else is: an over- or under-count is a harness
        // defect, and numbers from a defective harness are worse than none.
        assertEquals(posted, journalCount(workers) - journalsBefore, "journals written by $cell")
        return CellResult.of(cell, outcomes.toList(), elapsedNanos, locks, delta, sampler.queries)
    }

    private fun prepareWorker(
        cell: BenchmarkCell,
        worker: Int,
    ): Worker {
        val tenant = tenantFor(if (cell.fanOut == TenantFanOut.SPREAD) worker else 0)
        val accountSet = if (cell.overlap == AccountOverlap.SHARED) 0 else worker
        return Worker(tenant, legsFor(tenant, accountSet, cell.legs))
    }

    private fun tenantFor(index: Int): PostingTenantFixture.Tenant {
        while (tenants.size <= index) tenants += fixture.provisionTenant("bench-${tenants.size}")
        return tenants[index]
    }

    /** Half the legs debit an asset of the set, half credit a liability of it, 1.00 each. */
    private fun legsFor(
        tenant: PostingTenantFixture.Tenant,
        accountSet: Int,
        legCount: Int,
    ): List<PostingLeg> =
        (0 until legCount).map { index ->
            val debit = index < legCount / 2
            val account =
                accounts.getOrPut(AccountKey(tenant.organisationId, accountSet, index, debit)) {
                    val code = "B$accountSet-${if (debit) "D" else "C"}$index"
                    schema.insertAccount(
                        tenant.organisationId,
                        code,
                        if (debit) "ASSET" else "LIABILITY",
                    )
                }
            PostingLeg(account, if (debit) PostingSide.DEBIT else PostingSide.CREDIT, ONE_KES)
        }

    private fun timedPost(work: Worker): PostingOutcome {
        val attempts = AtomicInteger()
        val started = System.nanoTime()
        val posted =
            try {
                post(work.tenant, work.legs, attempts)
                true
            } catch (exhausted: ConflictException) {
                check(
                    exhausted.code == PostingErrorCodes.POSTING_RETRIES_EXHAUSTED,
                ) { exhausted.code }
                false
            }
        return PostingOutcome(posted, attempts.get(), System.nanoTime() - started)
    }

    private fun post(
        tenant: PostingTenantFixture.Tenant,
        legs: List<PostingLeg>,
        attempts: AtomicInteger = AtomicInteger(),
    ) = RequestContexts.with(
        RequestContext(
            tenant = TenantContext(tenant.organisationId),
            branch = BranchContext(tenant.branchId),
            actor = ActorContext(MAKER, null, null, null),
        ),
    ) {
        withRequestContext {
            val reference = "bench-${uuidV7()}"
            postings.execute("Posting a benchmark journal") {
                attempts.incrementAndGet()
                engine.post(
                    LedgerPostingRequest(
                        context = fixture.context(tenant),
                        source =
                            AccountingSourceReference(
                                "savings",
                                "SAVINGS_DEPOSIT",
                                UUID.nameUUIDFromBytes(reference.toByteArray()),
                                reference,
                            ),
                        eventCode = "SAVINGS_DEPOSIT",
                        entryType = JournalEntryType.STANDARD,
                    ),
                ) { ResolvedLegs(legs, null) }
            }
        }
    }

    private fun journalCount(workers: List<Worker>) =
        dsl.fetchCount(
            JOURNAL_ENTRY,
            JOURNAL_ENTRY.ORGANISATION_ID.`in`(workers.map { it.tenant.organisationId }.toSet()),
        )

    /**
     * What the write path leaves on disk, for the write-amplification reading (#54): per table the
     * heap and the indexes in bytes and each index by name, so a posting's index fan-out is the
     * report's own, not the documentation's. Read as the owner, after the last cell.
     */
    private fun storage(): Map<String, Any?> =
        PostgresCounters.TABLES.associateWith { table ->
            val qualified = "public.$table"
            linkedMapOf(
                "heap_bytes" to sizeOf("pg_relation_size", qualified),
                "index_bytes" to sizeOf("pg_indexes_size", qualified),
                "indexes" to
                    database.ownerDsl
                        .fetch(
                            "SELECT c.relname AS name," +
                                " pg_catalog.pg_relation_size(c.oid) AS bytes" +
                                " FROM pg_catalog.pg_index i" +
                                " JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid" +
                                " WHERE i.indrelid = '$qualified'::pg_catalog.regclass" +
                                " ORDER BY c.relname",
                        ).associate { it.get("name", String::class.java) to it.get("bytes") },
            )
        }

    private fun sizeOf(
        function: String,
        relation: String,
    ): Any? = database.ownerDsl.fetchValue("SELECT pg_catalog.$function('$relation')")

    private fun environment(): Map<String, Any?> =
        linkedMapOf(
            "postgres" to dsl.fetchValue("SELECT pg_catalog.version()"),
            "java" to Runtime.version().toString(),
            "available_processors" to Runtime.getRuntime().availableProcessors(),
            "pool_size" to (dataSource.unwrap(HikariDataSource::class.java)).maximumPoolSize,
            "isolation" to "SERIALIZABLE",
            "max_attempts" to PostingRetryPolicy.MAX_ATTEMPTS,
            "retry_delay_millis" to
                "${PostingRetryPolicy.MIN_BACKOFF_MILLIS}-${PostingRetryPolicy.MAX_BACKOFF_MILLIS}",
        )

    private fun write(report: Map<String, Any>) {
        val output = File(System.getProperty("benchmark.output", DEFAULT_OUTPUT))
        output.parentFile.mkdirs()
        ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .enable(SerializationFeature.INDENT_OUTPUT)
            .writerWithDefaultPrettyPrinter()
            .writeValue(output, report)
        println("Posting benchmark results: ${output.absolutePath}")
    }

    private data class AccountKey(
        val organisationId: UUID,
        val accountSet: Int,
        val index: Int,
        val debit: Boolean,
    )

    private data class Worker(
        val tenant: PostingTenantFixture.Tenant,
        val legs: List<PostingLeg>,
    )

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val ONE_KES = MonetaryAmount(BigDecimal("1.00"), "KES")
        const val DEFAULT_OUTPUT = "build/benchmark-results/posting-throughput.json"
        const val CELL_TIMEOUT_MINUTES = 30L

        /** Past the one-second interval at which other backends flush their statistics. */
        const val STATISTICS_FLUSH_MILLIS = 1_500L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
