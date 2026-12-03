package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.config.AccountingProperties
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Where a projection checkpoint may safely be taken: **the one implementation** of the rule every
 * as-of read applies (BAL-02, BAL-03).
 *
 * The per-account [DailyBalanceReader] and the tenant-wide
 * [com.finaxis.platform.accounting.application.reporting.LedgerBalanceSnapshot] (behind the trial
 * balance, the balance sheet and the openings of the income statement) used to carry a copy each,
 * kept identical by a comment. A rule this subtle does not survive being written twice: a failure
 * of it is a whole balanced journal vanishing from a balance, which no balanced-columns check can
 * see. Both now ask here, and `CheckpointRuleOnceRuleTests` fails the build if a third caller of
 * the journal-side read appears (the projection proof's frontier is the one other).
 *
 * ## The rule
 *
 * 1. `W` is the projection watermark, the latest business date the build has settled.
 * 2. The build re-scans from [ProjectionWindow.rescanFrom] `(W)`: `W` less
 *    [AccountingProperties.dailyBalanceTrailingDays]. Every journal recorded on or after that date
 *    is therefore **not yet trusted**, because the build has not yet (or has only just) re-read it.
 * 3. `P` is the earliest posting date any such journal touches. Every line the projection might be
 *    missing is dated on or after it.
 * 4. The checkpoint is `min(asOfDate, P - 1)`, or `asOfDate` when there is no such journal.
 *
 * ## Why the guard reaches back exactly as far as the build does
 *
 * A *backdated* posting takes no lock on `business_date`, so one that read business date `B` before
 * an advance can commit after the build for `B + 1` has run. The build catches it on the **next**
 * run, whose window starts at `W - trailing`. Until that run, the journal is in neither the
 * projection nor, if this guard started at `W` rather than at `W - trailing`, the delta: the guard
 * ignored it because its business date is below `W`, the checkpoint was taken after its posting
 * date, and the balance silently omitted it for up to a business day (BAL-02). Starting the guard
 * where the re-scan starts closes exactly that gap, and because both read [ProjectionWindow] the
 * two cannot drift apart.
 *
 * **Never double counted.** Lines dated on or before the checkpoint come only from the projection
 * and lines after it only from the journal, so a journal the next build then projects moves
 * wholly from one half to the other.
 *
 * **What remains.** A journal recorded more than `trailingDays` business days behind the watermark
 * is invisible to the build and to this guard alike. That is the assumption ADR 0027 states: a
 * posting transaction does not stay open across more business-date advances than the window holds
 * (the default is one, the ceiling seven). Zero is permitted and removes the net.
 */
@Component
class ProjectionCheckpointRule(
    private val store: DailyBalanceStore,
    private val journal: LedgerMovementSource,
    private val properties: AccountingProperties,
) {
    /** The checkpoint for a balance as of [asOfDate], and the watermark it was taken behind. */
    fun at(
        organisationId: UUID,
        asOfDate: LocalDate,
    ): ProjectionCheckpoint {
        val watermark = store.projectionWatermark(organisationId)
        val untrustedFrom =
            ProjectionWindow.rescanFrom(watermark, properties.dailyBalanceTrailingDays)
        val earliestUnprojected =
            journal.earliestPostingDateRecordedAfter(organisationId, untrustedFrom)
        val date =
            earliestUnprojected?.let { minOf(asOfDate, it.minusDays(1)) } ?: asOfDate
        return ProjectionCheckpoint(date = date, watermark = watermark)
    }
}

/**
 * The date a projection is complete for, never later than the balance's own date, and the watermark
 * it was derived from (null when nothing is projected).
 */
data class ProjectionCheckpoint(
    val date: LocalDate,
    val watermark: LocalDate?,
)

/**
 * The business date the daily-balance build re-scans from, which is also the business date the
 * as-of read stops trusting the projection at (BAL-02).
 *
 * One function so the two cannot disagree: the builder's window and the reader's guard are the same
 * date by construction.
 */
object ProjectionWindow {
    /**
     * [watermark] less [trailingDays], or null with no watermark, where the projection has never
     * been built and nothing is trusted.
     */
    fun rescanFrom(
        watermark: LocalDate?,
        trailingDays: Int,
    ): LocalDate? = watermark?.minusDays(trailingDays.toLong())
}
