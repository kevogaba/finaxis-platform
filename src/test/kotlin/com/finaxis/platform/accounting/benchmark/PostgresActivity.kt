package com.finaxis.platform.accounting.benchmark

import java.sql.Connection
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The cumulative counters the harness reads before and after a cell, as the issue lists them:
 * `pg_stat_database` for the database under test and `pg_stat_user_tables` for the four tables
 * every posting writes.
 */
data class PostgresCounters(
    val database: Map<String, Long>,
    val tables: Map<String, Map<String, Long>>,
) {
    /** `this - before`, counter by counter. */
    fun minus(before: PostgresCounters): PostgresCounters =
        PostgresCounters(
            database = database.mapValues { (key, value) -> value - (before.database[key] ?: 0) },
            tables =
                tables.mapValues { (table, counters) ->
                    counters.mapValues { (key, value) ->
                        value - (before.tables[table]?.get(key) ?: 0)
                    }
                },
        )

    /** Reads the counters on [connection]. */
    companion object {
        /** The tables every posting writes or locks. */
        val TABLES =
            listOf("journal_entry", "journal_line", "posting_request", "reference_sequence")

        private val DATABASE_COUNTERS = listOf("xact_commit", "xact_rollback", "deadlocks")
        private val WAL_COUNTERS = listOf("wal_records", "wal_bytes")
        private val TABLE_COUNTERS = listOf("n_tup_ins", "n_tup_upd", "seq_scan", "idx_scan")

        /**
         * Reads both views. The cumulative statistics are flushed by other backends when they go
         * idle, at most once a second, so the caller waits past that before reading the "after"
         * side; `pg_stat_clear_snapshot()` drops this backend's cached copy so the read is fresh.
         */
        fun read(connection: Connection): PostgresCounters {
            connection.createStatement().use {
                it.execute(
                    "SELECT pg_catalog.pg_stat_clear_snapshot()",
                )
            }
            val database =
                connection
                    .prepareStatement(
                        "SELECT xact_commit, xact_rollback, deadlocks" +
                            " FROM pg_catalog.pg_stat_database" +
                            " WHERE datname = pg_catalog.current_database()",
                    ).use { statement ->
                        statement.executeQuery().use { rows ->
                            check(rows.next()) { "pg_stat_database has no row for this database" }
                            DATABASE_COUNTERS.associateWith(rows::getLong)
                        }
                    }
            // Cluster-wide, unlike the view above: the harness owns the shared server for the run
            // (see the class that calls this), so the difference is the cell's own WAL.
            val wal =
                connection.createStatement().use { statement ->
                    statement
                        .executeQuery(
                            "SELECT wal_records, wal_bytes::bigint AS wal_bytes" +
                                " FROM pg_catalog.pg_stat_wal",
                        ).use { rows ->
                            check(rows.next()) { "pg_stat_wal has no row" }
                            WAL_COUNTERS.associateWith(rows::getLong)
                        }
                }
            val tables =
                connection
                    .prepareStatement(
                        "SELECT relname, n_tup_ins, n_tup_upd, COALESCE(seq_scan, 0) AS seq_scan," +
                            " COALESCE(idx_scan, 0) AS idx_scan" +
                            " FROM pg_catalog.pg_stat_user_tables" +
                            " WHERE schemaname = 'public' AND relname = ANY (?)",
                    ).use { statement ->
                        statement.setArray(
                            1,
                            connection.createArrayOf("text", TABLES.toTypedArray()),
                        )
                        statement.executeQuery().use { rows ->
                            buildMap {
                                while (rows.next()) {
                                    put(
                                        rows.getString("relname"),
                                        TABLE_COUNTERS.associateWith(rows::getLong),
                                    )
                                }
                            }
                        }
                    }
            return PostgresCounters(database + wal, tables)
        }
    }
}

/** What [LockWaitSampler] saw over one cell. */
data class LockWaitSamples(
    val samples: Int,
    val samplesWithWaiters: Int,
    val maxWaiters: Int,
    val meanWaiters: Double,
    /** Waiting backends times the interval, summed: an estimate of lock-wait time. */
    val estimatedWaitMillis: Long,
)

/**
 * Counts the backends of the database under test that wait on a heavyweight lock, on a schedule.
 *
 * Sampled rather than awaited, as #119 warns: a serialization failure never blocks, so a probe that
 * waits for a blocked backend cannot see an SSI conflict and would time out. One dedicated
 * connection for the whole cell, because a connection per sample would add backends, and
 * transactions, to what it measures; its own statements are counted in [queries] so the caller can
 * take them out of `xact_commit`.
 */
class LockWaitSampler(
    dataSource: DataSource,
    private val intervalMillis: Long,
) : AutoCloseable {
    private val connection: Connection = dataSource.connection.apply { autoCommit = true }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val counts = mutableListOf<Int>()
    private val statement =
        connection.prepareStatement(
            "SELECT pg_catalog.count(*) FROM pg_catalog.pg_stat_activity" +
                " WHERE datname = pg_catalog.current_database()" +
                " AND wait_event_type = 'Lock' AND pid <> pg_catalog.pg_backend_pid()",
        )

    /** Statements this sampler ran, each its own transaction. */
    @Volatile
    var queries: Int = 0
        private set

    /** Starts sampling. */
    fun start(): LockWaitSampler {
        scheduler.scheduleAtFixedRate(::sample, 0, intervalMillis, TimeUnit.MILLISECONDS)
        return this
    }

    private fun sample() {
        val waiting =
            statement.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        synchronized(counts) { counts += waiting }
        queries++
    }

    /** Stops sampling and summarises what was seen. */
    fun stop(): LockWaitSamples {
        scheduler.shutdown()
        check(scheduler.awaitTermination(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            "the lock-wait sampler did not stop"
        }
        val seen = synchronized(counts) { counts.toList() }
        return LockWaitSamples(
            samples = seen.size,
            samplesWithWaiters = seen.count { it > 0 },
            maxWaiters = seen.maxOrNull() ?: 0,
            meanWaiters = if (seen.isEmpty()) 0.0 else seen.average(),
            estimatedWaitMillis = seen.sumOf { it.toLong() } * intervalMillis,
        )
    }

    override fun close() {
        scheduler.shutdownNow()
        statement.close()
        connection.close()
    }

    private companion object {
        const val STOP_TIMEOUT_SECONDS = 10L
    }
}
