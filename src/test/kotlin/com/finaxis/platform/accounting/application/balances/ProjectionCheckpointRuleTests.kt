package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.config.AccountingProperties
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The one rule for where an as-of read may take its checkpoint, and the one date the reader's guard
 * and the build's re-scan share (BAL-02, BAL-03).
 *
 * The assertions are about **which business date the rule hands the journal read**: that argument
 * is the whole of BAL-02, because a guard that starts at the watermark while the build re-scans
 * behind it leaves a straggler in neither the projection nor the delta.
 */
class ProjectionCheckpointRuleTests {
    private val org = UUID.randomUUID()
    private val watermark = LocalDate.of(2026, 8, 11)

    @Test
    fun `the guard starts where the build's re-scan starts, for every trailing window`() {
        listOf(0, 1, 3, AccountingProperties.MAXIMUM_DAILY_BALANCE_TRAILING_DAYS).forEach { days ->
            val journal = RecordingJournal(earliest = null)
            val rule = rule(watermark, journal, days)

            rule.at(org, watermark)

            assertEquals(
                watermark.minusDays(days.toLong()),
                journal.askedAfter.single(),
                "with $days trailing days the reader distrusts exactly what the build re-reads",
            )
            assertEquals(
                ProjectionWindow.rescanFrom(watermark, days),
                journal.askedAfter.single(),
                "and it is the shared ProjectionWindow date, not a second computation of it",
            )
        }
    }

    @Test
    fun `a projection that was never built distrusts every journal`() {
        val journal = RecordingJournal(earliest = LocalDate.of(2026, 1, 5))
        val rule = rule(watermark = null, journal)

        val checkpoint = rule.at(org, LocalDate.of(2026, 8, 20))

        assertNull(journal.askedAfter.single(), "no watermark: no business-date floor at all")
        assertEquals(LocalDate.of(2026, 1, 4), checkpoint.date, "behind the first posting")
        assertNull(checkpoint.watermark)
    }

    @Test
    fun `the checkpoint is the day before the earliest untrusted posting, at most as-of`() {
        val journal = RecordingJournal(earliest = LocalDate.of(2026, 8, 10))
        val rule = rule(watermark, journal)

        assertEquals(
            LocalDate.of(2026, 8, 9),
            rule.at(org, LocalDate.of(2026, 8, 14)).date,
            "retreats before the earliest line the projection may be missing",
        )
        assertEquals(
            LocalDate.of(2026, 8, 5),
            rule.at(org, LocalDate.of(2026, 8, 5)).date,
            "a balance dated before that already sits behind it",
        )
    }

    @Test
    fun `with nothing untrusted the checkpoint is the balance's own date`() {
        val rule = rule(watermark, RecordingJournal(earliest = null))

        val checkpoint = rule.at(org, LocalDate.of(2026, 8, 14))

        assertEquals(LocalDate.of(2026, 8, 14), checkpoint.date)
        assertEquals(watermark, checkpoint.watermark)
    }

    @Test
    fun `the shared window is the watermark less the trailing days, and null without one`() {
        assertNull(ProjectionWindow.rescanFrom(null, 1))
        assertEquals(watermark, ProjectionWindow.rescanFrom(watermark, 0))
        assertEquals(watermark.minusDays(1), ProjectionWindow.rescanFrom(watermark, 1))
    }

    private fun rule(
        watermark: LocalDate?,
        journal: RecordingJournal,
        trailingDays: Int = AccountingProperties.DEFAULT_DAILY_BALANCE_TRAILING_DAYS,
    ) = ProjectionCheckpointRule(
        FixedWatermarkStore(watermark),
        journal,
        AccountingProperties(dailyBalanceTrailingDays = trailingDays),
    )

    /**
     * Answers one watermark and refuses every other read: the rule asks nothing else of a store.
     */
    private class FixedWatermarkStore(
        private val watermark: LocalDate?,
    ) : DailyBalanceStore {
        override fun projectionWatermark(organisationId: UUID): LocalDate? = watermark

        override fun lastRowBefore(
            key: BalanceKey,
            before: LocalDate,
        ): DailyBalanceRow? = unread()

        override fun latestRowAsOf(
            key: BalanceKey,
            asOfDate: LocalDate,
        ): DailyBalanceRow? = unread()

        override fun seriesOf(
            organisationId: UUID,
            accountId: UUID,
            branchId: UUID?,
        ): List<BalanceKey> = unread()

        override fun deleteFrom(
            key: BalanceKey,
            fromDate: LocalDate,
        ): Int = unread()

        override fun insertAll(
            rows: List<DailyBalanceRow>,
            builtAt: java.time.Instant,
            builtForBusinessDate: LocalDate,
        ): Unit = unread()

        override fun openingChainBreaks(
            organisationId: UUID,
            accountId: UUID,
            fromDate: LocalDate,
            toDate: LocalDate,
        ): List<OpeningChainBreak> = unread()

        override fun drift(
            organisationId: UUID,
            accountId: UUID,
            fromDate: LocalDate,
            toDate: LocalDate,
        ): List<ProjectionDrift> = unread()

        private fun <T> unread(): T = error("the checkpoint rule reads only the watermark")
    }

    /** Records the business date the rule asks about and answers a fixed earliest posting date. */
    private class RecordingJournal(
        private val earliest: LocalDate?,
    ) : LedgerMovementSource {
        val askedAfter = mutableListOf<LocalDate?>()

        override fun earliestPostingDateRecordedAfter(
            organisationId: UUID,
            afterBusinessDate: LocalDate?,
        ): LocalDate? {
            askedAfter += afterBusinessDate
            return earliest
        }

        override fun seriesAffectedBetween(
            organisationId: UUID,
            fromBusinessDate: LocalDate,
            toBusinessDate: LocalDate,
            functionalCurrency: String,
        ): List<AffectedSeries> = unread()

        override fun earliestBusinessDate(organisationId: UUID): LocalDate? = unread()

        override fun signedBalanceBefore(
            key: BalanceKey,
            before: LocalDate,
            accountCurrency: String,
        ): SignedBalances = unread()

        override fun journalSeriesOf(
            organisationId: UUID,
            accountId: UUID,
            branchId: UUID?,
            functionalCurrency: String,
        ): List<BalanceKey> = unread()

        override fun movementsFrom(
            key: BalanceKey,
            fromDate: LocalDate,
            accountCurrency: String,
        ): List<DailyMovement> = unread()

        override fun movementsForAccountFrom(
            organisationId: UUID,
            accountId: UUID,
            fromDate: LocalDate,
            functionalCurrency: String,
            accountCurrency: String,
        ): List<DailyMovement> = unread()

        override fun signedMovement(
            organisationId: UUID,
            accountId: UUID,
            branchId: UUID?,
            afterDate: LocalDate,
            toDate: LocalDate,
        ): SignedBalances = unread()

        private fun <T> unread(): T = error("the checkpoint rule reads only the earliest date")
    }
}
