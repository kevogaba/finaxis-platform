package com.finaxis.platform.accounting.benchmark

/**
 * Where a cell's postings land: all in one tenant, so every posting takes that tenant's gapless
 * `JOURNAL` counter, or one tenant per worker, so no two concurrent postings share a counter.
 * The difference between the two at the same concurrency is the counter's cost (#119, question 3).
 */
enum class TenantFanOut { SINGLE, SPREAD }

/**
 * Which accounts a cell's postings touch. `SHARED`: every worker posts to the same accounts.
 * `DISJOINT`: each worker has accounts of its own. Only meaningful for [TenantFanOut.SINGLE]: under
 * [TenantFanOut.SPREAD] every worker has a tenant, and so accounts, of its own.
 */
enum class AccountOverlap { SHARED, DISJOINT }

/** One cell of the matrix: everything that varies between two measured runs. */
data class BenchmarkCell(
    val variant: String,
    val concurrency: Int,
    val fanOut: TenantFanOut,
    val overlap: AccountOverlap,
    val legs: Int,
)

/**
 * The matrix and its sizes, read from system properties so `./gradlew postingBenchmark` can pass
 * them through (`-Pbenchmark.concurrency=1,8` becomes `-Dbenchmark.concurrency=1,8`). Every value
 * has a default, chosen to finish in minutes on a developer machine rather than to be exhaustive.
 */
data class PostingBenchmarkPlan(
    val concurrency: List<Int>,
    val fanOuts: List<TenantFanOut>,
    val overlaps: List<AccountOverlap>,
    val legs: List<Int>,
    val variants: List<String>,
    val postingsPerCell: Int,
    val warmupPostings: Int,
    val warmupLegs: Int,
    val samplerIntervalMillis: Long,
) {
    init {
        require(concurrency.all { it > 0 }) { "benchmark.concurrency must be positive" }
        require(legs.all { it >= 2 && it % 2 == 0 }) {
            "benchmark.legs must be even and at least 2: half the legs debit, half credit"
        }
        require(postingsPerCell > 0) { "benchmark.postings-per-cell must be positive" }
        require(warmupPostings >= 0) { "benchmark.warmup-postings must not be negative" }
        require(warmupLegs >= 2 && warmupLegs % 2 == 0) {
            "benchmark.warmup-legs must be even and at least 2"
        }
        require(samplerIntervalMillis > 0) { "benchmark.sampler-interval-millis must be positive" }
        require(variants.isNotEmpty()) { "benchmark.variants must name at least one variant" }
    }

    /**
     * Every cell, variant outermost so a variant's database change is installed once. A spread
     * cell is listed once, as [AccountOverlap.DISJOINT], whatever [overlaps] says: separate tenants
     * cannot share an account.
     */
    fun cells(): List<BenchmarkCell> =
        variants.flatMap { variant ->
            legs.flatMap { legCount ->
                fanOuts.flatMap { fanOut ->
                    val cellOverlaps =
                        if (fanOut == TenantFanOut.SPREAD) {
                            listOf(AccountOverlap.DISJOINT)
                        } else {
                            overlaps
                        }
                    cellOverlaps.flatMap { overlap ->
                        concurrency.map { level ->
                            BenchmarkCell(variant, level, fanOut, overlap, legCount)
                        }
                    }
                }
            }
        }

    /** Reads the plan from system properties. */
    companion object {
        /** The variant that changes nothing in the database. */
        const val BASELINE = "baseline"

        /** Builds the plan from `benchmark.*` system properties, defaulting each. */
        fun fromSystemProperties(): PostingBenchmarkPlan =
            PostingBenchmarkPlan(
                concurrency = ints("benchmark.concurrency", "1,4,8"),
                fanOuts = names("benchmark.fan-out", "single,spread").map(TenantFanOut::valueOf),
                overlaps =
                    names("benchmark.overlap", "shared,disjoint").map(AccountOverlap::valueOf),
                legs = ints("benchmark.legs", "2,10,50"),
                variants = list("benchmark.variants", BASELINE),
                postingsPerCell = int("benchmark.postings-per-cell", "200"),
                warmupPostings = int("benchmark.warmup-postings", "1000"),
                warmupLegs = int("benchmark.warmup-legs", "10"),
                samplerIntervalMillis = int("benchmark.sampler-interval-millis", "10").toLong(),
            )

        private fun list(
            key: String,
            default: String,
        ) = System
            .getProperty(key)
            .orEmpty()
            .ifBlank { default }
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)

        private fun names(
            key: String,
            default: String,
        ) = list(key, default).map(String::uppercase)

        private fun ints(
            key: String,
            default: String,
        ) = list(key, default).map(String::toInt)

        private fun int(
            key: String,
            default: String,
        ) = ints(key, default).single()
    }
}
