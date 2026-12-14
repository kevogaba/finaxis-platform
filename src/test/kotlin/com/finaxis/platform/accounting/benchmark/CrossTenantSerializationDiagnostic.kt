package com.finaxis.platform.accounting.benchmark

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.zaxxer.hikari.HikariDataSource
import org.jooq.Configuration
import org.jooq.DSLContext
import org.jooq.ExecuteContext
import org.jooq.ExecuteListener
import org.jooq.conf.ParamType
import org.jooq.impl.DefaultExecuteListenerProvider
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.math.BigDecimal
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.sql.DataSource
import kotlin.concurrent.withLock

/**
 * #419 diagnostic, not a test: which SIREAD (predicate) locks make postings in two different
 * tenants abort each other with `40001` under `SERIALIZABLE`.
 *
 * Tagged `ssi-diagnostic`, so neither `test` nor `postingBenchmark` runs it. Run it with
 * `./gradlew ssiDiagnostic`. It warms up as
 * [PostingThroughputBenchmark] does (1000 ten-leg postings in a tenant of its own, then `ANALYZE`),
 * provisions two tenants, and then, per round, posts once in tenant A and once in tenant B in two
 * open `SERIALIZABLE` transactions, both fully written (deferred triggers fired early with
 * `SET CONSTRAINTS ALL IMMEDIATE`) before either commits. It records:
 *
 * - every SIREAD lock each statement of each posting added or removed (a jOOQ execute listener
 *   diffs `pg_locks` for the backend after every statement; trigger and RI-check locks show up on
 *   the statement that fired them);
 * - each transaction's write set: heap tuples it inserted or updated (`pageinspect`, by xid) and
 *   the btree leaf pages its new index entries landed on;
 * - the overlap: each lock of one transaction a write of the other conflicts with, by
 *   PostgreSQL's conflict-in rules (heap insert checks the relation lock only; heap update and
 *   delete check tuple, page and relation; a btree insert checks the leaf page it lands on and the
 *   relation);
 * - which commit failed, with SQLSTATE, message and detail.
 *
 * Output goes to stdout and `build/benchmark-results/cross-tenant-ssi.txt`.
 *
 * The long and branching functions carry narrow Detekt suppressions on purpose: they are
 * straight-line report printing and lock arithmetic for an instrument nobody ships, and splitting
 * them would hide the order of what is printed from the reader of the output.
 *
 * What it proved for #419 (ADR 0052): before `V50`, every round listed a relation-level lock on
 * `journal_entry`, taken by `V13`'s append trigger on the `journal_line` insert, and one on
 * `reference_sequence`, taken by the journal-number allocator; either alone is enough for the
 * two-way read-write cycle between two tenants. After `V50` only the `reference_sequence` lock is
 * left while that table is a few pages (the owner's decision: leave it to the optimiser). A
 * relation-level lock on a table another tenant writes to is the finding to look for. Optional
 * `-Pbenchmark.diag-variants=<names>` installs benchmark variants first, `diag-filler-postings=<n>`
 * puts a tenant with rows between A and B, and `diag-chain=true` adds a third tenant.
 */
@Tag("ssi-diagnostic")
@TestPropertySource(
    properties = [
        "spring.datasource.hikari.maximum-pool-size=10",
        "namastack.outbox.polling.fixed.interval=1h",
    ],
)
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class CrossTenantSerializationDiagnostic(
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val dataSource: DataSource,
    private val transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fixture = PostingTenantFixture(dsl, organisationProvisioningService, engine, MAKER)
    private val schema = JournalSchemaFixture(dsl)
    private val out = StringBuilder()
    private val owner: Connection by lazy {
        database.ownerDataSource.connection.also { it.autoCommit = true }
    }

    @Test
    @Suppress("CyclomaticComplexMethod", "LongMethod") // instrument code
    fun `diagnoses cross-tenant SIREAD conflicts`() {
        owner.createStatement().use {
            it.execute("CREATE SCHEMA IF NOT EXISTS diag")
            it.execute("CREATE EXTENSION IF NOT EXISTS pageinspect SCHEMA diag")
        }
        log("== settings")
        listOf(
            "max_pred_locks_per_transaction",
            "max_pred_locks_per_relation",
            "max_pred_locks_per_page",
            "server_version",
        ).forEach { log("  $it = ${scalar("SHOW $it")}") }

        warmUp()
        val tenantA = fixture.provisionTenant("diag-a")
        // A tenant provisioned between A and B, and given rows, sits between them in every
        // organisation-leading index, so A and B no longer share a leaf page there.
        val filler = System.getProperty("benchmark.diag-filler-postings", "0").toInt()
        if (filler > 0) {
            val middle = fixture.provisionTenant("diag-filler")
            val legs = legsFor(middle, 2)
            repeat(filler) { post(middle, legs) }
            log("filler tenant ${middle.organisationId} with $filler two-leg postings")
        }
        val tenantB = fixture.provisionTenant("diag-b")
        val tenantC =
            if (CHAIN) {
                if (filler > 0) {
                    val middle = fixture.provisionTenant("diag-filler-2")
                    val legs = legsFor(middle, 2)
                    repeat(filler) { post(middle, legs) }
                }
                fixture.provisionTenant("diag-c")
            } else {
                null
            }
        log("tenant A = ${tenantA.organisationId}, tenant B = ${tenantB.organisationId}")
        val variants =
            System.getProperty("benchmark.diag-variants", "").split(',').filter(String::isNotBlank)
        variants.forEach { variant ->
            log("installing variant $variant")
            database.ownerDsl.execute(
                requireNotNull(javaClass.getResource("/benchmark/variants/$variant/install.sql"))
                    .readText(),
            )
        }

        val listener = LockDiffListener()
        val configuration: Configuration = dsl.configuration()
        val originalProviders = configuration.executeListenerProviders()
        configuration.set(*(originalProviders + DefaultExecuteListenerProvider(listener)))
        val tally = linkedMapOf<String, Int>()
        try {
            enableAutoExplain()
            for (legs in listOf(2, 10)) {
                val legsA = legsFor(tenantA, legs)
                val legsB = legsFor(tenantB, legs)
                // Settle each tenant first: its first posting differs from its steady state.
                repeat(3) {
                    post(tenantA, legsA)
                    post(tenantB, legsB)
                }
                if (tenantC != null) {
                    val legsC = legsFor(tenantC, legs)
                    repeat(3) { post(tenantC, legsC) }
                    val chain = listOf(tenantA to legsA, tenantB to legsB, tenantC to legsC)
                    repeat(ROUNDS) { round ->
                        tally.merge(
                            "legs=$legs ${chainRound(listener, legs, round, chain)}",
                            1,
                            Int::plus,
                        )
                    }
                    continue
                }
                repeat(ROUNDS) { round ->
                    val aFirst = round % 2 == 0
                    val outcome =
                        round(listener, legs, round, tenantA, legsA, tenantB, legsB, aFirst)
                    tally.merge("legs=$legs $outcome", 1, Int::plus)
                }
            }
        } finally {
            configuration.set(*originalProviders)
            disableAutoExplain()
        }
        log("== tally")
        tally.forEach { (key, count) -> log("  $key: $count") }
        explainCaptured(listener)
        val file = File("build/benchmark-results/cross-tenant-ssi.txt")
        file.parentFile.mkdirs()
        file.writeText(out.toString())
        println("Diagnostic written to ${file.absolutePath}")
    }

    private fun warmUp() {
        val tenant = fixture.provisionTenant("diag-warmup")
        val legs = legsFor(tenant, WARMUP_LEGS)
        repeat(WARMUP_POSTINGS) { post(tenant, legs) }
        database.ownerDsl.execute(
            "ANALYZE public.journal_entry, public.journal_line, public.posting_request, " +
                "public.reference_sequence",
        )
    }

    /** auto_explain for the application login's new connections, nested statements included. */
    private fun enableAutoExplain() {
        val role = SharedTestContainers.APP_LOGIN_ROLE
        SharedTestContainers.executeAsSuperuser(
            "ALTER ROLE $role SET session_preload_libraries = 'auto_explain'",
            "ALTER ROLE $role SET auto_explain.log_min_duration = 0",
            "ALTER ROLE $role SET auto_explain.log_nested_statements = on",
            "ALTER ROLE $role SET auto_explain.log_format = 'text'",
        )
        dataSource.unwrap(HikariDataSource::class.java).hikariPoolMXBean.softEvictConnections()
    }

    private fun disableAutoExplain() {
        SharedTestContainers.executeAsSuperuser(
            "ALTER ROLE ${SharedTestContainers.APP_LOGIN_ROLE} RESET ALL",
        )
        dataSource.unwrap(HikariDataSource::class.java).hikariPoolMXBean.softEvictConnections()
    }

    @Suppress("LongParameterList") // instrument code
    private fun round(
        listener: LockDiffListener,
        legs: Int,
        round: Int,
        tenantA: PostingTenantFixture.Tenant,
        legsA: List<PostingLeg>,
        tenantB: PostingTenantFixture.Tenant,
        legsB: List<PostingLeg>,
        aCommitsFirst: Boolean,
    ): String {
        log(
            "\n================ legs=$legs round=$round " +
                "commit order=${if (aCommitsFirst) "A,B" else "B,A"}",
        )
        listener.reset()
        val aReady = CountDownLatch(1)
        val bReady = CountDownLatch(1)
        val aCommit = CountDownLatch(1)
        val bCommit = CountDownLatch(1)
        val pids = MutableList<Int?>(2) { null }
        val results = arrayOfNulls<String>(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val fa =
                pool.submit {
                    results[0] =
                        openPosting("A", tenantA, legsA, listener, pids, 0, aReady, aCommit)
                }
            // Sequential: A posts in full, then B. Lock-step: A and B alternate statement by
            // statement, so each reads before the other writes as often as the engine allows.
            if (!LOCKSTEP) {
                check(aReady.await(1, TimeUnit.MINUTES)) { "A never got ready" }
            }
            val fb =
                pool.submit {
                    results[1] =
                        openPosting("B", tenantB, legsB, listener, pids, 1, bReady, bCommit)
                }
            check(bReady.await(1, TimeUnit.MINUTES))
            check(aReady.await(1, TimeUnit.MINUTES))
            report(listener, pids)
            val first = if (aCommitsFirst) aCommit to fa else bCommit to fb
            val second = if (aCommitsFirst) bCommit to fb else aCommit to fa
            first.first.countDown()
            first.second.get(1, TimeUnit.MINUTES)
            second.first.countDown()
            second.second.get(1, TimeUnit.MINUTES)
        }
        log("result A: ${results[0]}")
        log("result B: ${results[1]}")
        return "A=${results[0]!!.substringBefore(':')} B=${results[1]!!.substringBefore(':')}" +
            " (order ${if (aCommitsFirst) "A,B" else "B,A"})"
    }

    /**
     * Three tenants provisioned one after another (adjacent in every organisation-leading index):
     * A, then B, then C post in full, each before the next starts, none committing; then C, B and
     * A commit in that order. With page-level edges A->B and B->C only (no cycle between any two),
     * B is the pivot SSI aborts once C has committed.
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // instrument code
    private fun chainRound(
        listener: LockDiffListener,
        legs: Int,
        round: Int,
        chain: List<Pair<PostingTenantFixture.Tenant, List<PostingLeg>>>,
    ): String {
        val names = listOf("A", "B", "C")
        log("\n================ CHAIN legs=$legs round=$round: post A, B, C; commit C, B, A")
        listener.reset()
        val ready = names.map { CountDownLatch(1) }
        val commit = names.map { CountDownLatch(1) }
        val pids = MutableList<Int?>(names.size) { null }
        val results = arrayOfNulls<String>(names.size)
        Executors.newFixedThreadPool(names.size).use { pool ->
            val futures =
                names.indices.map { i ->
                    pool
                        .submit {
                            results[i] =
                                openPosting(
                                    names[i],
                                    chain[i].first,
                                    chain[i].second,
                                    listener,
                                    pids,
                                    i,
                                    ready[i],
                                    commit[i],
                                )
                        }.also { check(ready[i].await(1, TimeUnit.MINUTES)) }
                }
            listener.steps.forEach { step ->
                log("-- [${step.tx}] ${step.sql.take(SQL_PREVIEW)}")
                step.added.forEach { log("     + $it") }
            }
            val locks = pids.map { pid -> if (pid == null) emptyList() else siread(pid) }
            val writes = pids.map { pid -> if (pid == null) WriteSet.EMPTY else writeSet(pid) }
            for (reader in names.indices) {
                for (writer in names.indices) {
                    if (writer <= reader) continue
                    val overlaps = overlaps(locks[reader], writes[writer])
                    log(
                        "== ${names[reader]} reads -> later ${names[writer]} writes: " +
                            "${overlaps.size}",
                    )
                    overlaps.forEach { log("  $it") }
                }
            }
            for (i in names.indices.reversed()) {
                commit[i].countDown()
                futures[i].get(1, TimeUnit.MINUTES)
            }
        }
        names.indices.forEach { log("result ${names[it]}: ${results[it]}") }
        return names.indices.joinToString(" ", prefix = "CHAIN ") {
            "${names[it]}=${results[it]!!.substringBefore(':')}"
        }
    }

    /** Opens a SERIALIZABLE transaction, posts, fires deferred triggers, waits, then commits. */
    @Suppress("LongParameterList", "TooGenericExceptionCaught") // instrument code
    private fun openPosting(
        name: String,
        tenant: PostingTenantFixture.Tenant,
        legs: List<PostingLeg>,
        listener: LockDiffListener,
        pids: MutableList<Int?>,
        index: Int,
        ready: CountDownLatch,
        commit: CountDownLatch,
    ): String {
        var phase = "posting"
        return try {
            inContext(tenant) {
                val template =
                    TransactionTemplate(transactionManager).apply {
                        isolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE
                    }
                template.executeWithoutResult {
                    listener.begin(name)
                    try {
                        engine.post(request(tenant)) { ResolvedLegs(legs, null) }
                        dsl.execute("SET CONSTRAINTS ALL IMMEDIATE")
                        pids[index] = listener.pid()
                    } finally {
                        listener.end()
                    }
                    phase = "waiting"
                    ready.countDown()
                    commit.await()
                    phase = "commit"
                }
            }
            "COMMITTED"
        } catch (failure: Throwable) {
            ready.countDown()
            "FAILED at $phase: ${describe(failure)}"
        }
    }

    @Suppress("CyclomaticComplexMethod") // instrument code
    private fun report(
        listener: LockDiffListener,
        pids: MutableList<Int?>,
    ) {
        listener.steps.forEach { step ->
            log("-- [${step.tx}] ${step.sql.take(SQL_PREVIEW)}")
            step.added.forEach { log("     + $it") }
            step.removed.forEach { log("     - $it") }
        }
        val names = listOf("A", "B")
        val locks = pids.map { pid -> if (pid == null) emptyList() else siread(pid) }
        val writes = pids.map { pid -> if (pid == null) WriteSet.EMPTY else writeSet(pid) }
        names.forEachIndexed { i, name ->
            log("== $name pid=${pids[i]} SIREAD locks (${locks[i].size})")
            locks[i]
                .groupBy { it.relation to it.locktype }
                .forEach { (key, group) ->
                    log(
                        "  ${key.first} ${key.second}: " +
                            group.joinToString { lock -> lock.coordinates() },
                    )
                }
            log("== $name writes")
            writes[i].heap.groupBy { it.relation }.forEach { (rel, tuples) ->
                log("  heap $rel: " + tuples.joinToString { "${it.kind}(${it.page},${it.tuple})" })
            }
            writes[i].index.groupBy { it.relation }.forEach { (rel, entries) ->
                log("  index $rel leaf pages: " + entries.map { it.page }.distinct().sorted())
            }
        }
        for ((reader, writer) in listOf(0 to 1, 1 to 0)) {
            val overlaps = overlaps(locks[reader], writes[writer])
            log(
                "== rw-conflicts ${names[reader]} reads -> ${names[writer]} writes: " +
                    "${overlaps.size}",
            )
            overlaps.forEach { log("  $it") }
        }
    }

    @Suppress("CyclomaticComplexMethod") // instrument code
    private fun overlaps(
        locks: List<Siread>,
        writes: WriteSet,
    ): List<String> {
        val written = writes.heap.map { it.relation }.toSet() + writes.index.map { it.relation }
        return locks.flatMap { lock ->
            when (lock.locktype) {
                "relation" -> {
                    if (lock.relation in written) {
                        listOf("RELATION lock on ${lock.relation} vs a write to it")
                    } else {
                        emptyList()
                    }
                }

                "page" -> {
                    writes.heap
                        .filter {
                            it.kind != "insert" && it.relation == lock.relation &&
                                it.page == lock.page
                        }.map {
                            "PAGE ${lock.relation}:${lock.page} vs heap ${it.kind} " +
                                "(${it.page},${it.tuple})"
                        } +
                        writes.index
                            .filter { it.relation == lock.relation && it.page == lock.page }
                            .distinctBy { it.page }
                            .map {
                                "PAGE ${lock.relation}:${lock.page} vs index insert into that leaf"
                            }
                }

                "tuple" -> {
                    writes.heap
                        .filter {
                            it.kind != "insert" && it.relation == lock.relation &&
                                it.page == lock.page && it.tuple == lock.tuple
                        }.map { "TUPLE ${lock.relation}:${lock.coordinates()} vs heap ${it.kind}" }
                }

                else -> {
                    emptyList()
                }
            }
        }
    }

    private fun siread(pid: Int): List<Siread> =
        owner
            .prepareStatement(
                """
                SELECT l.locktype, c.relname, c.relkind::text, l.page, l.tuple
                FROM pg_catalog.pg_locks l LEFT JOIN pg_catalog.pg_class c ON c.oid = l.relation
                WHERE l.mode = 'SIReadLock' AND l.pid = ?
                ORDER BY 2, 1, 4, 5
                """.trimIndent(),
            ).use { statement ->
                statement.setInt(1, pid)
                statement.executeQuery().use { rs ->
                    generateSequence {
                        if (rs.next()) {
                            Siread(
                                rs.getString(1),
                                "${rs.getString(2)}(${rs.getString(3)})",
                                rs.getObject(4) as Int?,
                                rs.getObject(5) as Int?,
                            )
                        } else {
                            null
                        }
                    }.toList()
                }
            }

    @Suppress("CyclomaticComplexMethod", "LongMethod") // instrument code
    private fun writeSet(pid: Int): WriteSet {
        val xid =
            owner
                .prepareStatement(
                    "SELECT transactionid::text FROM pg_catalog.pg_locks " +
                        "WHERE pid = ? AND locktype = 'transactionid' AND granted",
                ).use { s ->
                    s.setInt(1, pid)
                    s.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                } ?: return WriteSet.EMPTY
        val heap =
            owner
                .prepareStatement(
                    """
                    SELECT c.relname, b.blkno, h.lp,
                           CASE WHEN h.t_xmin::text = ? THEN 'insert'
                                ELSE 'update/delete' END
                    FROM pg_catalog.pg_class c
                    CROSS JOIN LATERAL pg_catalog.generate_series(
                        0, (pg_catalog.pg_relation_size(c.oid) / 8192)::int - 1) b (blkno)
                    CROSS JOIN LATERAL diag.heap_page_items(
                        diag.get_raw_page(c.oid::regclass::text, b.blkno)) h
                    WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r'
                      AND (h.t_xmin::text = ?
                           OR (h.t_xmax::text = ? AND (h.t_infomask & 128) = 0))
                    ORDER BY 1, 2, 3
                    """.trimIndent(),
                ).use { s ->
                    s.setString(1, xid)
                    s.setString(2, xid)
                    s.setString(3, xid)
                    s.executeQuery().use { rs ->
                        generateSequence {
                            if (rs.next()) {
                                HeapWrite(
                                    rs.getString(1),
                                    rs.getInt(2),
                                    rs.getInt(3),
                                    rs.getString(4),
                                )
                            } else {
                                null
                            }
                        }.toList()
                    }
                }
        val inserted = heap.filter { it.kind == "insert" }.groupBy { it.relation }
        val index =
            inserted.flatMap { (table, tuples) ->
                val tids = tuples.map { "(${it.page},${it.tuple})" }.toTypedArray()
                owner
                    .prepareStatement(
                        """
                        SELECT ic.relname, b.blkno
                        FROM pg_catalog.pg_index x
                        JOIN pg_catalog.pg_class ic ON ic.oid = x.indexrelid
                        JOIN pg_catalog.pg_am am ON am.oid = ic.relam AND am.amname = 'btree'
                        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
                        CROSS JOIN LATERAL pg_catalog.generate_series(
                            1, (pg_catalog.pg_relation_size(ic.oid) / 8192)::int - 1) b (blkno)
                        CROSS JOIN LATERAL diag.bt_page_stats(ic.oid::regclass::text, b.blkno) st
                        CROSS JOIN LATERAL diag.bt_page_items(ic.oid::regclass::text, b.blkno) it
                        WHERE t.relname = ? AND t.relnamespace = 'public'::regnamespace
                          AND st.type = 'l'
                          AND EXISTS (
                            SELECT 1 FROM pg_catalog.unnest(
                                COALESCE(it.tids, ARRAY[it.htid])) AS tid (v)
                            WHERE tid.v::text = ANY (?))
                        ORDER BY 1, 2
                        """.trimIndent(),
                    ).use { s ->
                        s.setString(1, table)
                        s.setArray(2, owner.createArrayOf("text", tids))
                        s.executeQuery().use { rs ->
                            generateSequence {
                                if (rs.next()) {
                                    IndexWrite(
                                        "${rs.getString(1)}(i)",
                                        rs.getInt(2),
                                    )
                                } else {
                                    null
                                }
                            }.toList()
                        }
                    }
            }
        return WriteSet(heap.map { it.copy(relation = "${it.relation}(r)") }, index)
    }

    /** EXPLAINs every distinct statement the diagnostic rounds captured, as the owner. */
    private fun explainCaptured(listener: LockDiffListener) {
        log("\n== EXPLAIN of the captured posting statements (owner connection)")
        listener.captured.forEach { sql ->
            if (sql.startsWith("SET ", ignoreCase = true)) return@forEach
            log("\n-- $sql")
            runCatching {
                owner.createStatement().use { s ->
                    s.executeQuery("EXPLAIN (COSTS OFF) $sql").use { rs ->
                        while (rs.next()) log("   ${rs.getString(1)}")
                    }
                }
            }.onFailure { log("   (explain failed: ${it.message})") }
        }
        log(
            "\nNested statements (RI checks, triggers) are in the PostgreSQL server log, " +
                "through auto_explain: docker logs <postgres container>",
        )
    }

    private fun scalar(sql: String): String =
        owner.createStatement().use { s ->
            s.executeQuery(sql).use { rs ->
                rs.next()
                rs.getString(1)
            }
        }

    private fun legsFor(
        tenant: PostingTenantFixture.Tenant,
        legCount: Int,
    ): List<PostingLeg> =
        (0 until legCount).map { index ->
            val debit = index < legCount / 2
            val code = "DG${if (debit) "D" else "C"}$index"
            val account =
                dsl
                    .fetchValue(
                        "SELECT id FROM public.gl_account " +
                            "WHERE organisation_id = ? AND account_code = ?",
                        tenant.organisationId,
                        code,
                    )?.let { it as UUID }
                    ?: schema.insertAccount(
                        tenant.organisationId,
                        code,
                        if (debit) "ASSET" else "LIABILITY",
                    )
            PostingLeg(account, if (debit) PostingSide.DEBIT else PostingSide.CREDIT, ONE_KES)
        }

    private fun <T> inContext(
        tenant: PostingTenantFixture.Tenant,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(tenant.organisationId),
                branch = BranchContext(tenant.branchId),
                actor = ActorContext(MAKER, null, null, null),
            ),
        ) { withRequestContext(block) }

    private fun request(tenant: PostingTenantFixture.Tenant): LedgerPostingRequest {
        val reference = "diag-${uuidV7()}"
        return LedgerPostingRequest(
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
        )
    }

    private fun post(
        tenant: PostingTenantFixture.Tenant,
        legs: List<PostingLeg>,
    ) = inContext(tenant) {
        postings.execute("Posting a diagnostic journal") {
            engine.post(request(tenant)) { ResolvedLegs(legs, null) }
        }
    }

    private fun describe(failure: Throwable): String {
        val sql =
            generateSequence(failure) { it.cause }
                .filterIsInstance<java.sql.SQLException>()
                .firstOrNull()
        return if (sql != null) {
            "SQLSTATE ${sql.sqlState}: ${sql.message?.replace('\n', ' ')}"
        } else {
            "${failure.javaClass.simpleName}: ${failure.message}"
        }
    }

    private fun log(line: String) {
        println(line)
        out.append(line).append('\n')
    }

    private data class Siread(
        val locktype: String,
        val relation: String,
        val page: Int?,
        val tuple: Int?,
    ) {
        fun coordinates() =
            when (locktype) {
                "relation" -> "*"
                "page" -> "p$page"
                else -> "($page,$tuple)"
            }

        override fun toString() = "$relation $locktype ${coordinates()}"
    }

    private data class HeapWrite(
        val relation: String,
        val page: Int,
        val tuple: Int,
        val kind: String,
    )

    private data class IndexWrite(
        val relation: String,
        val page: Int,
    )

    private data class WriteSet(
        val heap: List<HeapWrite>,
        val index: List<IndexWrite>,
    ) {
        companion object {
            val EMPTY = WriteSet(emptyList(), emptyList())
        }
    }

    private data class Step(
        val tx: String,
        val sql: String,
        val added: List<Siread>,
        val removed: List<Siread>,
    )

    /**
     * After every jOOQ statement on a thread that [begin] marked, diffs the backend's SIREAD locks
     * through the owner connection and records what the statement added and removed.
     */
    private inner class LockDiffListener : ExecuteListener {
        private val name = ThreadLocal<String?>()
        private val backend = ThreadLocal<Int?>()
        private val before = ThreadLocal<Set<Siread>>()
        val steps = java.util.concurrent.CopyOnWriteArrayList<Step>()
        val captured: MutableSet<String> =
            java.util.Collections.synchronizedSet(linkedSetOf<String>())

        fun reset() {
            steps.clear()
            turn.withLock {
                current = "A"
                done.clear()
            }
        }

        private val turn = ReentrantLock()
        private val turned = turn.newCondition()
        private var current = "A"
        private val done = mutableSetOf<String>()

        fun begin(tx: String) {
            name.set(tx)
            backend.remove()
            before.set(emptySet())
        }

        fun end() {
            val tx = name.get()
            name.remove()
            if (tx != null) {
                turn.withLock {
                    done += tx
                    turned.signalAll()
                }
            }
        }

        override fun executeStart(ctx: ExecuteContext) {
            val tx = name.get() ?: return
            if (!LOCKSTEP) return
            turn.withLock {
                val other = if (tx == "A") "B" else "A"
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOCKSTEP_WAIT_SECONDS)
                while (current != tx && other !in done && System.nanoTime() < deadline) {
                    turned.await(LOCKSTEP_POLL_MILLIS, TimeUnit.MILLISECONDS)
                }
            }
        }

        private fun pass(tx: String) {
            if (!LOCKSTEP) return
            turn.withLock {
                current = if (tx == "A") "B" else "A"
                turned.signalAll()
            }
        }

        fun pid(): Int? = backend.get()

        override fun executeEnd(ctx: ExecuteContext) {
            val tx = name.get() ?: return
            val pid =
                backend.get() ?: ctx
                    .connection()!!
                    .createStatement()
                    .use { s ->
                        s.executeQuery("SELECT pg_catalog.pg_backend_pid()").use { rs ->
                            rs.next()
                            rs.getInt(1)
                        }
                    }.also(backend::set)
            val now = synchronized(owner) { siread(pid).toSet() }
            val previous = before.get()
            before.set(now)
            val sql =
                ctx.query()?.getSQL(ParamType.INLINED)
                    ?: ctx.batchQueries().firstOrNull()?.getSQL(ParamType.INLINED)
                    ?: ctx.sql()
                    ?: "?"
            captured += sql
            steps += Step(tx, sql, (now - previous).toList(), (previous - now).toList())
            pass(tx)
        }
    }

    private companion object {
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val ONE_KES = MonetaryAmount(BigDecimal("1.00"), "KES")
        const val WARMUP_POSTINGS = 1000
        const val WARMUP_LEGS = 10
        const val ROUNDS = 4
        val CHAIN = System.getProperty("benchmark.diag-chain", "false").toBoolean()
        val LOCKSTEP = System.getProperty("benchmark.diag-lockstep", "false").toBoolean()
        const val LOCKSTEP_WAIT_SECONDS = 10L
        const val LOCKSTEP_POLL_MILLIS = 50L
        const val SQL_PREVIEW = 400
    }
}
