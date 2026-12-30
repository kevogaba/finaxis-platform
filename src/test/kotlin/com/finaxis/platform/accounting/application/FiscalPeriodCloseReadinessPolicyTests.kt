package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingCloseReadiness
import com.finaxis.platform.accounting.CloseReadinessSnapshot
import com.finaxis.platform.accounting.PeriodCloseCheck
import com.finaxis.platform.accounting.PeriodCloseReadinessSnapshot
import com.finaxis.platform.accounting.PostingPeriodAvailability
import com.finaxis.platform.accounting.RetainedEarningsReadiness
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reporting.AccountCurrencyMovement
import com.finaxis.platform.accounting.application.reporting.AccountMovement
import com.finaxis.platform.accounting.application.reporting.JournalDetail
import com.finaxis.platform.accounting.application.reporting.LedgerCursor
import com.finaxis.platform.accounting.application.reporting.LedgerMovement
import com.finaxis.platform.accounting.application.reporting.LedgerReportingQueries
import com.finaxis.platform.accounting.application.reporting.LedgerWalkPosition
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationCloseCheck
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.common.application.ConflictException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Every branch of the close guards, with each collaborator replaced by a fake so a guard can be
 * made to fail in isolation (#363, COA-02). The database-backed behaviour, and the locking that
 * makes the answers the ones the close decides on, is `FiscalPeriodCloseGuardsIntegrationTests`
 * and `FiscalPeriodCloseRaceIntegrationTests`.
 */
class FiscalPeriodCloseReadinessPolicyTests {
    private val businessDates = FakeBusinessDates()
    private val readiness = FakeReadiness()
    private val predecessors = FakePredecessors()
    private val ledger = FakeLedger()
    private val years = FakeYears()
    private val moduleWork = mutableListOf<String?>()
    private val meters = SimpleMeterRegistry()

    private val period =
        FiscalPeriodSnapshot(
            FiscalPeriodKey(ORG, UUID.randomUUID()),
            LocalDate.of(2027, 2, 1),
            LocalDate.of(2027, 2, 28),
            FiscalPeriodStatus.OPEN,
        )

    @Test
    fun `a period whose business date has passed its last day and which has no obstacle closes`() {
        businessDates.date = LocalDate.of(2027, 3, 1)

        val evidence = policy().requireReady(period, beforePeriodEnd = false)

        assertEquals(LocalDate.of(2027, 3, 1), evidence.businessDate)
        assertEquals(false, evidence.periodEndOverridden)
    }

    @Test
    fun `a stale revaluation refuses the close, and the accounts revalued join the proof`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        fxRevaluation =
            FxRevaluationCloseCheck {
                throw ConflictException(code = "accounting.fx_revaluation_not_current")
            }
        assertEquals("accounting.fx_revaluation_not_current", refusal())

        fxRevaluation = FxRevaluationCloseCheck { 3 }
        assertEquals(3, policy().requireReady(period, beforePeriodEnd = false).accountsRevalued)
    }

    @Test
    fun `the last day itself is not yet ended`() {
        businessDates.date = LocalDate.of(2027, 2, 28)

        assertEquals("accounting.fiscal_period_not_ended", refusal())
    }

    @Test
    fun `an explicit override closes before the period ends and is recorded as overridden`() {
        businessDates.date = LocalDate.of(2027, 2, 10)

        val evidence = policy().requireReady(period, beforePeriodEnd = true)

        assertEquals(true, evidence.periodEndOverridden)
    }

    @Test
    fun `an override that is not needed is not recorded as used`() {
        businessDates.date = LocalDate.of(2027, 3, 1)

        assertEquals(
            false,
            policy().requireReady(period, beforePeriodEnd = true).periodEndOverridden,
        )
    }

    @Test
    fun `the override reaches the period end guard and no other`() {
        businessDates.date = LocalDate.of(2027, 2, 10)
        predecessors.previous = period.copy(status = FiscalPeriodStatus.OPEN)
        assertEquals(
            "accounting.fiscal_period_previous_not_closed",
            refusal(beforePeriodEnd = true),
        )

        predecessors.previous = null
        readiness.pending = 2
        assertEquals(
            "accounting.fiscal_period_pending_manual_journals",
            refusal(beforePeriodEnd = true),
        )

        readiness.pending = 0
        ledger.movements =
            listOf(AccountMovement(UUID.randomUUID(), BigDecimal("5"), BigDecimal.ZERO))
        assertEquals(
            "accounting.fiscal_period_trial_balance_unbalanced",
            refusal(beforePeriodEnd = true),
        )
    }

    @Test
    fun `a tenant with no business date cannot close, override or not`() {
        businessDates.date = null

        assertEquals("accounting.business_date_unavailable", refusal())
        assertEquals("accounting.business_date_unavailable", refusal(beforePeriodEnd = true))
    }

    @Test
    fun `the previous period must be closed or locked, and the first period has none`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        FiscalPeriodStatus.entries.forEach { status ->
            predecessors.previous = period.copy(status = status)
            val closed =
                status == FiscalPeriodStatus.CLOSED || status == FiscalPeriodStatus.LOCKED
            if (closed) {
                policy().requireReady(period, beforePeriodEnd = false)
            } else {
                assertEquals("accounting.fiscal_period_previous_not_closed", refusal(), "$status")
            }
        }
        predecessors.previous = null
        policy().requireReady(period, beforePeriodEnd = false)
    }

    @Test
    fun `the predecessor is locked, and only after the period itself was`() {
        businessDates.date = LocalDate.of(2027, 3, 1)

        policy().requireReady(period, beforePeriodEnd = false)

        assertEquals(listOf(period), predecessors.asked, "asked once, for this period")
    }

    @Test
    fun `a manual journal pending for the period blocks and the count is passed through`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        readiness.pending = 3

        assertEquals("accounting.fiscal_period_pending_manual_journals", refusal())
        assertEquals(
            listOf(
                Triple(period.startDate, period.endDate, LocalDate.of(2027, 3, 1)),
            ),
            readiness.asked,
        )
    }

    @Test
    fun `a reconciliation break blocks only where the deployment asks for it`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        readiness.breaks = 2

        policy().requireReady(period, beforePeriodEnd = false)
        assertEquals(
            "accounting.fiscal_period_reconciliation_break",
            refusal(AccountingProperties(closeRequiresNoReconciliationBreak = true)),
        )
    }

    @Test
    fun `unequal debits and credits refuse the close and equal ones are recorded`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        ledger.movements =
            listOf(
                AccountMovement(UUID.randomUUID(), BigDecimal("100.50"), BigDecimal.ZERO),
                AccountMovement(UUID.randomUUID(), BigDecimal.ZERO, BigDecimal("100.4")),
            )
        assertEquals("accounting.fiscal_period_trial_balance_unbalanced", refusal())

        ledger.movements =
            listOf(
                AccountMovement(UUID.randomUUID(), BigDecimal("100.50"), BigDecimal.ZERO),
                AccountMovement(UUID.randomUUID(), BigDecimal.ZERO, BigDecimal("100.500000")),
            )
        val evidence = policy().requireReady(period, beforePeriodEnd = false)

        assertEquals(0, BigDecimal("100.50").compareTo(evidence.debitTotal))
        assertEquals(0, BigDecimal("100.50").compareTo(evidence.creditTotal))
        assertEquals(2, evidence.accountsMoved)
        assertEquals(period.startDate to period.endDate, ledger.windows.last())
    }

    @Test
    fun `a close refused for an unbalanced period records period_close_trial_balance`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        ledger.movements =
            listOf(AccountMovement(UUID.randomUUID(), BigDecimal("5"), BigDecimal.ZERO))

        assertEquals("accounting.fiscal_period_trial_balance_unbalanced", refusal())

        assertEquals(1.0, violations("period_close_trial_balance"))
    }

    @Test
    fun `a balanced close and a refusal of another guard record no integrity violation`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        ledger.movements =
            listOf(
                AccountMovement(UUID.randomUUID(), BigDecimal("7"), BigDecimal.ZERO),
                AccountMovement(UUID.randomUUID(), BigDecimal.ZERO, BigDecimal("7")),
            )
        policy().requireReady(period, beforePeriodEnd = false)
        readiness.pending = 1
        assertEquals("accounting.fiscal_period_pending_manual_journals", refusal())

        assertEquals(0.0, violations("period_close_trial_balance"))
    }

    @Test
    fun `evidence round trips through the transition-log metadata`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        ledger.movements =
            listOf(
                AccountMovement(UUID.randomUUID(), BigDecimal("12.340000"), BigDecimal.ZERO),
                AccountMovement(UUID.randomUUID(), BigDecimal.ZERO, BigDecimal("12.340000")),
            )
        val evidence = policy().requireReady(period, beforePeriodEnd = false)

        val read =
            FiscalPeriodCloseEvidence.fromMetadata(
                evidence.toMetadata()[FiscalPeriodCloseEvidence.KEY] as Map<*, *>,
            )

        assertEquals(evidence, read)
        assertTrue(FiscalPeriodCloseEvidence.fromMetadata(null) == null)
    }

    private fun finalPeriod(otherPeriodsNotClosed: Long = 0) =
        FiscalYearPosition(
            fiscalYearId = UUID.randomUUID(),
            yearStart = LocalDate.of(2027, 1, 1),
            yearEnd = period.endDate,
            isFinalPeriod = true,
            otherPeriodsNotClosed = otherPeriodsNotClosed,
            finalPeriodClosed = false,
            laterYearClosedPeriods = 0,
        )

    @Test
    fun `the final period of a year closes with its year-end position as evidence`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        years.position = finalPeriod()

        val evidence = policy().requireReady(period, beforePeriodEnd = false)

        assertEquals(years.position, evidence.yearEnd)
    }

    @Test
    fun `a period that is not the final one carries no year-end position`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        years.position = finalPeriod().copy(isFinalPeriod = false, otherPeriodsNotClosed = 4)

        assertEquals(null, policy().requireReady(period, beforePeriodEnd = false).yearEnd)
    }

    @Test
    fun `the final period never takes the override of the period end`() {
        businessDates.date = LocalDate.of(2027, 2, 10)
        years.position = finalPeriod()

        assertEquals("accounting.fiscal_period_not_ended", refusal(beforePeriodEnd = true))
    }

    @Test
    fun `another period of the year that is not closed refuses the final close`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        years.position = finalPeriod(otherPeriodsNotClosed = 2)

        assertEquals("accounting.fiscal_year_has_open_period", refusal())
    }

    @Test
    fun `an inter-branch imbalance refuses the close before the year rules are asked`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        years.position = finalPeriod()
        years.retainedEarnings = false
        interBranch =
            InterBranchCloseCheck {
                throw ConflictException(
                    code = PostingErrorCodes.INTER_BRANCH_NOT_ZERO,
                    safeDetail = "The inter-branch account does not net to zero.",
                )
            }

        assertEquals("accounting.inter_branch_not_zero", refusal())
    }

    @Test
    fun `a year with no active retained earnings account cannot be closed`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        years.position = finalPeriod()
        years.retainedEarnings = false

        assertEquals("accounting.retained_earnings_account_missing", refusal())
    }

    @Test
    fun `a period with no obstacle has no problem`() {
        businessDates.date = LocalDate.of(2027, 3, 1)

        assertEquals(emptyList(), problems())
    }

    @Test
    fun `every obstacle is told at once, without a lock and without a finding`() {
        businessDates.date = LocalDate.of(2027, 2, 10)
        predecessors.previous = period.copy(status = FiscalPeriodStatus.OPEN)
        readiness.pending = 2
        readiness.breaks = 1
        years.position = finalPeriod(otherPeriodsNotClosed = 2)
        years.retainedEarnings = false
        fxRevaluation =
            FxRevaluationCloseCheck {
                throw ConflictException(code = "accounting.fx_revaluation_not_current")
            }
        interBranch =
            InterBranchCloseCheck {
                throw ConflictException(code = PostingErrorCodes.INTER_BRANCH_NOT_ZERO)
            }
        moduleWork += "Savings interest is still to be posted."
        ledger.movements =
            listOf(AccountMovement(UUID.randomUUID(), BigDecimal("5"), BigDecimal.ZERO))

        assertEquals(
            listOf(
                "accounting.fiscal_period_not_ended",
                "accounting.fiscal_period_previous_not_closed",
                "accounting.fiscal_period_pending_manual_journals",
                "accounting.fiscal_period_reconciliation_break",
                "accounting.fx_revaluation_not_current",
                "accounting.inter_branch_not_zero",
                PostingErrorCodes.PERIOD_WORK_OUTSTANDING,
                "accounting.fiscal_year_has_open_period",
                "accounting.retained_earnings_account_missing",
                "accounting.fiscal_period_trial_balance_unbalanced",
            ),
            problems(AccountingProperties(closeRequiresNoReconciliationBreak = true)),
        )
        assertEquals(emptyList(), predecessors.asked, "a question takes no lock")
        assertEquals(0.0, violations("period_close_trial_balance"), "only a refused close counts")
    }

    @Test
    fun `the override of the period end answers for a close before it, but not a year's last`() {
        businessDates.date = LocalDate.of(2027, 2, 10)
        assertEquals(emptyList(), problems(beforePeriodEnd = true))

        years.position = finalPeriod()
        assertEquals(
            listOf("accounting.fiscal_period_not_ended"),
            problems(beforePeriodEnd = true),
        )
    }

    @Test
    fun `without a business date nothing else can be judged`() {
        businessDates.date = null
        readiness.pending = 2

        assertEquals(listOf("accounting.business_date_unavailable"), problems())
    }

    @Test
    fun `work a module has still to post into the period refuses the close until it is done`() {
        businessDates.date = LocalDate.of(2027, 3, 1)
        moduleWork += "Savings interest is still to be posted."

        val refused =
            assertFailsWith<ConflictException> {
                policy().requireReady(period, beforePeriodEnd = false)
            }
        assertEquals(PostingErrorCodes.PERIOD_WORK_OUTSTANDING, refused.code)
        assertEquals("Savings interest is still to be posted.", refused.safeDetail)

        policy().requireReady(period, beforePeriodEnd = false)
    }

    private fun problems(
        properties: AccountingProperties = AccountingProperties(),
        beforePeriodEnd: Boolean = false,
    ): List<String> = policy(properties).problemsOf(period, beforePeriodEnd).map { it.code }

    private fun refusal(
        properties: AccountingProperties = AccountingProperties(),
        beforePeriodEnd: Boolean = false,
    ): String =
        assertFailsWith<ConflictException> {
            policy(properties).requireReady(period, beforePeriodEnd)
        }.code

    private var fxRevaluation = FxRevaluationCloseCheck { 0 }

    private var interBranch = InterBranchCloseCheck {}

    private fun policy(properties: AccountingProperties = AccountingProperties()) =
        FiscalPeriodCloseReadinessPolicy(
            businessDates,
            readiness,
            predecessors,
            ledger,
            properties,
            fxRevaluation,
            interBranch,
            years,
            AccountingTelemetry(meters, ObservationRegistry.NOOP),
            listOf(PeriodCloseCheck { _, _, _ -> moduleWork.removeFirstOrNull() }),
        )

    private fun violations(check: String): Double =
        meters
            .find("finaxis.accounting.integrity.violations")
            .tags("check", check)
            .counter()
            ?.count() ?: 0.0

    private class FakeBusinessDates : AccountingBusinessDateLookup {
        var date: LocalDate? = LocalDate.of(2027, 3, 1)

        override fun currentBusinessDate(organisationId: UUID) =
            date?.let { AccountingBusinessDate(organisationId, it, true) }

        override fun currentBusinessDateForPosting(organisationId: UUID) =
            currentBusinessDate(organisationId)
    }

    private class FakeReadiness : AccountingCloseReadiness {
        var pending = 0L
        var breaks = 0L
        val asked = mutableListOf<Triple<LocalDate, LocalDate, LocalDate>>()

        override fun snapshot(organisationId: UUID) = CloseReadinessSnapshot(0, 0, 0)

        override fun periodCloseSnapshot(
            organisationId: UUID,
            startDate: LocalDate,
            endDate: LocalDate,
            businessDate: LocalDate,
        ): PeriodCloseReadinessSnapshot {
            asked += Triple(startDate, endDate, businessDate)
            return PeriodCloseReadinessSnapshot(pending, breaks)
        }

        override fun postingPeriodAvailability(
            organisationId: UUID,
            date: LocalDate,
        ) = PostingPeriodAvailability.OPEN

        override fun retainedEarningsReadiness(
            organisationId: UUID,
            businessDate: LocalDate,
        ) = RetainedEarningsReadiness.NOT_DUE
    }

    private class FakePredecessors : FiscalPeriodPredecessorStore {
        var previous: FiscalPeriodSnapshot? = null
        val asked = mutableListOf<FiscalPeriodSnapshot>()

        override fun lockPrecedingForShare(period: FiscalPeriodSnapshot): FiscalPeriodSnapshot? {
            asked += period
            return previous
        }

        override fun findPreceding(period: FiscalPeriodSnapshot): FiscalPeriodSnapshot? = previous
    }

    private class FakeLedger : LedgerReportingQueries {
        var movements = emptyList<AccountMovement>()
        val windows = mutableListOf<Pair<LocalDate?, LocalDate>>()

        override fun movementsByAccount(
            organisationId: UUID,
            branchId: UUID?,
            fromDate: LocalDate?,
            toDate: LocalDate,
        ): List<AccountMovement> {
            assertEquals(null, branchId, "the close proves the whole tenant, not one branch")
            windows += fromDate to toDate
            return movements
        }

        override fun accountCurrencyMovements(
            organisationId: UUID,
            branchId: UUID?,
            fromDate: LocalDate?,
            toDate: LocalDate,
            accountIds: Collection<UUID>,
        ): List<AccountCurrencyMovement> = error("not read by a close")

        override fun movementsForAccount(
            organisationId: UUID,
            accountId: UUID,
            branchId: UUID?,
            fromDate: LocalDate,
            toDate: LocalDate,
            after: LedgerCursor?,
            pageSize: Int,
        ): List<LedgerMovement> = error("not read by a close")

        override fun snapshotToken(): String = error("not read by a close")

        override fun recordedBehindCursor(
            organisationId: UUID,
            accountId: UUID,
            branchId: UUID?,
            fromDate: LocalDate,
            behind: LedgerWalkPosition,
        ): Boolean = error("not read by a close")

        override fun journalByEntryNumber(
            organisationId: UUID,
            entryNumber: Long,
        ): JournalDetail? = error("not read by a close")

        override fun journalById(
            organisationId: UUID,
            journalEntryId: UUID,
        ): JournalDetail? = error("not read by a close")
    }

    private companion object {
        val ORG: UUID = UUID.fromString("10000000-0000-0000-0000-000000000001")
    }
}

/** A year store whose answers a test sets; by default every period is an ordinary one. */
private class FakeYears : FiscalYearStructureStore {
    var position: FiscalYearPosition? = null
    var retainedEarnings = true

    override fun positionOf(period: FiscalPeriodSnapshot) = position

    override fun hasActiveRetainedEarnings(organisationId: UUID) = retainedEarnings
}
