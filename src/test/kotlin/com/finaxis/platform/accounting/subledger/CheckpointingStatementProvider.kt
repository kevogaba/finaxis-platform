package com.finaxis.platform.accounting.subledger

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerMovement
import com.finaxis.platform.accounting.SubledgerMovementPage
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementCursor
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.SubledgerStatementQuery
import java.math.BigDecimal
import java.time.LocalDate
import java.util.TreeMap
import java.util.UUID

/**
 * A sub-ledger that **keeps a checkpoint**, in memory, so the conformance suite has an
 * implementation whose checkpoint it can actually test (BAL-09).
 *
 * The general ledger's own provider sums a position from inception, so `settle()` was a no-op for
 * every run of [SubledgerStatementContract] and the obligation *"a movement backdated behind a
 * checkpoint still appears"* could not fail: any sum-from-inception provider passes it. This one
 * does what the port's KDoc says a high-velocity position's owner would: [settle] takes a
 * checkpoint (a sparse series of daily closing balances, carried forward), and a balance is the
 * checkpoint plus a delta read from the movements themselves.
 *
 * [Defect.NAIVE_CHECKPOINT] is the mistake the obligation exists for, planted so the suite is shown
 * to fail it: taking the checkpoint at the latest day it covers, which places a movement dated
 * behind it, recorded after, in neither half.
 */
class CheckpointingStatementProvider(
    private val defect: Defect = Defect.NONE,
) : SubledgerStatementProvider {
    /** The defects the suite's meta-test proves it catches. */
    enum class Defect {
        /** A correct provider. */
        NONE,

        /** The checkpoint is taken at the latest day it covers, never behind a late arrival. */
        NAIVE_CHECKPOINT,

        /** Never reports a movement recorded behind the cursor: the stale rule ignored (#396). */
        IGNORES_STALE,

        /**
         * Keeps the first watermark it minted for every later page, so a movement a page served
         * is later taken for one recorded behind the cursor: the per-page snapshot ignored (#396).
         */
        FIRST_WATERMARK,
    }

    private class Entry(
        val sequence: Long,
        val reference: String,
        val postingDate: LocalDate,
        val amount: BigDecimal,
    ) {
        val id: UUID = UUID(0L, sequence)
    }

    private class Checkpoint(
        val consumed: Long,
        val closings: TreeMap<LocalDate, BigDecimal>,
    )

    private val entries = mutableListOf<Entry>()
    private val checkpoints = mutableMapOf<String, Checkpoint>()

    /** How many checkpoints have been taken: proof that a scenario really called `settle()`. */
    var checkpointsTaken: Int = 0
        private set

    override val providerName: String = "test.checkpointing"

    override fun supports(kind: ControlSubledgerKind): Boolean = true

    /** Records [amount] against [reference], dated [postingDate], in recording order. */
    fun record(
        reference: String,
        postingDate: LocalDate,
        amount: BigDecimal,
    ) {
        entries += Entry(entries.size.toLong() + 1, reference, postingDate, amount)
    }

    /** Takes a checkpoint covering everything recorded for [reference] so far. */
    fun settle(reference: String) {
        val covered = entries.filter { it.reference == reference }
        var running = BigDecimal.ZERO
        val closings = TreeMap<LocalDate, BigDecimal>()
        covered.sortedBy { it.postingDate }.forEach { entry ->
            running = running.add(entry.amount)
            closings[entry.postingDate] = running
        }
        checkpoints[reference] = Checkpoint(entries.size.toLong(), closings)
        checkpointsTaken++
    }

    override fun openingBalanceAt(
        position: SubledgerPosition,
        branchId: UUID?,
        asOfDate: LocalDate,
    ): BigDecimal {
        val own = entries.filter { it.reference == position.reference }
        val checkpoint = checkpoints[position.reference]
        if (checkpoint == null) {
            return own.filter { !it.postingDate.isAfter(asOfDate) }.sumOf { it.amount }
        }
        val latestCovered = checkpoint.closings.lastKey()
        val earliestSince =
            own.filter { it.sequence > checkpoint.consumed }.minOfOrNull { it.postingDate }
        val checkpointDate =
            when {
                defect == Defect.NAIVE_CHECKPOINT -> minOf(asOfDate, latestCovered)
                earliestSince != null -> minOf(asOfDate, earliestSince.minusDays(1))
                else -> asOfDate
            }
        val base = checkpoint.closings.floorEntry(checkpointDate)?.value ?: BigDecimal.ZERO
        val delta =
            own
                .filter {
                    it.postingDate.isAfter(checkpointDate) &&
                        !it.postingDate.isAfter(asOfDate)
                }.sumOf { it.amount }
        return base.add(delta)
    }

    override fun movements(query: SubledgerStatementQuery): SubledgerMovementPage {
        val pageSize = query.pageSize ?: DEFAULT_PAGE_SIZE
        val cursor = query.cursor
        val fetched =
            entries
                .filter { it.reference == query.position.reference }
                .filter { !it.postingDate.isBefore(query.fromDate) }
                .filter { !it.postingDate.isAfter(query.toDate) }
                .filter { cursor == null || after(it, cursor) }
                .sortedWith(compareBy({ it.postingDate }, { it.sequence }))
                .take(pageSize + 1)
        val page = fetched.take(pageSize)
        return SubledgerMovementPage(
            movements =
                page.map {
                    SubledgerMovement(
                        movementId = it.id,
                        postingDate = it.postingDate,
                        signedAmount = it.amount,
                        currencyCode = "KES",
                        narrative = null,
                    )
                },
            nextCursor =
                page.lastOrNull().takeIf { fetched.size > pageSize }?.let {
                    SubledgerStatementCursor(it.postingDate, it.id)
                },
        )
    }

    private var firstWatermark: String? = null

    /** `seq:N`: how many movements had been recorded when the page read. */
    override fun currentWatermark(): String {
        val now = "seq:${entries.size}"
        if (defect != Defect.FIRST_WATERMARK) {
            return now
        }
        return firstWatermark ?: now.also { firstWatermark = it }
    }

    override fun recordedBehindConsumedRange(
        position: SubledgerPosition,
        branchId: UUID?,
        cursor: SubledgerStatementCursor,
    ): Boolean {
        val through = cursor.recordedThrough.removePrefix("seq:").toLong()
        return defect != Defect.IGNORES_STALE &&
            entries.any {
                it.reference == position.reference &&
                    it.sequence > through &&
                    !after(it, cursor)
            }
    }

    /** Whether [entry] sorts strictly after [cursor] in `(posting_date, id)` order. */
    private fun after(
        entry: Entry,
        cursor: SubledgerStatementCursor,
    ): Boolean =
        entry.postingDate.isAfter(cursor.postingDate) ||
            (
                entry.postingDate == cursor.postingDate &&
                    entry.sequence > cursor.movementId.leastSignificantBits
            )

    private companion object {
        const val DEFAULT_PAGE_SIZE = 25
    }
}
