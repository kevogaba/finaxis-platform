package com.finaxis.platform.accounting.benchmark

import java.util.Locale
import kotlin.math.ceil

/** One posting as the harness saw it: whether it committed, in how many attempts, how long. */
data class PostingOutcome(
    val posted: Boolean,
    val attempts: Int,
    val elapsedNanos: Long,
)

/** Latency over a cell's postings, successful or not, in milliseconds. */
data class Latency(
    val p50: Double,
    val p95: Double,
    val p99: Double,
    val max: Double,
) {
    /** Nearest-rank percentiles of [nanos]. */
    companion object {
        private const val NANOS_PER_MILLI = 1_000_000.0
        private const val P50 = 0.50
        private const val P95 = 0.95
        private const val P99 = 0.99

        /** Summarises [nanos]; all zero for an empty cell. */
        fun of(nanos: List<Long>): Latency {
            if (nanos.isEmpty()) return Latency(0.0, 0.0, 0.0, 0.0)
            val sorted = nanos.sorted()

            fun rank(fraction: Double) =
                sorted[(ceil(fraction * sorted.size).toInt() - 1).coerceIn(sorted.indices)] /
                    NANOS_PER_MILLI
            return Latency(rank(P50), rank(P95), rank(P99), sorted.last() / NANOS_PER_MILLI)
        }
    }
}

/**
 * One cell's measurements, as #119's acceptance criteria list them. `postgres` is the before/after
 * difference of the cumulative statistics, with the lock-wait sampler's own transactions already
 * taken out of `xact_commit`.
 */
data class CellResult(
    val cell: BenchmarkCell,
    val postings: Int,
    val posted: Int,
    val retriesExhausted: Int,
    val exhaustedPerThousand: Double,
    val elapsedMillis: Long,
    val throughputPerSecond: Double,
    val latencyMillis: Latency,
    val meanAttemptsPerSuccess: Double,
    val maxAttemptsPerSuccess: Int,
    val lockWait: LockWaitSamples,
    val postgres: PostgresCounters,
) {
    /** Builds the result from the raw outcomes. */
    companion object {
        private const val PER_THOUSAND = 1_000.0
        private const val NANOS_PER_SECOND = 1_000_000_000.0
        private const val NANOS_PER_MILLI = 1_000_000L

        /** Summarises [outcomes], measured over [elapsedNanos] of wall time. */
        @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
        fun of(
            cell: BenchmarkCell,
            outcomes: List<PostingOutcome>,
            elapsedNanos: Long,
            lockWait: LockWaitSamples,
            postgres: PostgresCounters,
            samplerQueries: Int,
        ): CellResult {
            val successes = outcomes.filter(PostingOutcome::posted)
            val exhausted = outcomes.size - successes.size
            val commits = (postgres.database["xact_commit"] ?: 0) - samplerQueries
            return CellResult(
                cell = cell,
                postings = outcomes.size,
                posted = successes.size,
                retriesExhausted = exhausted,
                exhaustedPerThousand =
                    if (outcomes.isEmpty()) 0.0 else exhausted * PER_THOUSAND / outcomes.size,
                elapsedMillis = elapsedNanos / NANOS_PER_MILLI,
                throughputPerSecond = successes.size * NANOS_PER_SECOND / elapsedNanos,
                latencyMillis = Latency.of(outcomes.map(PostingOutcome::elapsedNanos)),
                meanAttemptsPerSuccess = successes.map(PostingOutcome::attempts).average(),
                maxAttemptsPerSuccess = successes.maxOfOrNull(PostingOutcome::attempts) ?: 0,
                lockWait = lockWait,
                postgres =
                    postgres.copy(database = postgres.database + ("xact_commit" to commits)),
            )
        }
    }
}

/** The human-readable table printed after a run; the JSON file is the record. */
fun table(results: List<CellResult>): String =
    buildString {
        appendLine(
            row(
                "variant",
                "legs",
                "fan-out",
                "overlap",
                "conc",
                "post/s",
                "p50 ms",
                "p99 ms",
                "max ms",
                "att/ok",
                "att max",
                "exh/1k",
                "lock smp",
                "rollback",
            ),
        )
        results.forEach { result ->
            appendLine(
                row(
                    result.cell.variant,
                    result.cell.legs.toString(),
                    result.cell.fanOut.name,
                    result.cell.overlap.name,
                    result.cell.concurrency.toString(),
                    "%.1f".format(Locale.ROOT, result.throughputPerSecond),
                    "%.1f".format(Locale.ROOT, result.latencyMillis.p50),
                    "%.1f".format(Locale.ROOT, result.latencyMillis.p99),
                    "%.1f".format(Locale.ROOT, result.latencyMillis.max),
                    "%.2f".format(Locale.ROOT, result.meanAttemptsPerSuccess),
                    result.maxAttemptsPerSuccess.toString(),
                    "%.1f".format(Locale.ROOT, result.exhaustedPerThousand),
                    result.lockWait.samplesWithWaiters.toString(),
                    (result.postgres.database["xact_rollback"] ?: 0).toString(),
                ),
            )
        }
    }

private const val COLUMN_WIDTH = 9

private fun row(vararg cells: String) = cells.joinToString(" ") { it.padStart(COLUMN_WIDTH) }
