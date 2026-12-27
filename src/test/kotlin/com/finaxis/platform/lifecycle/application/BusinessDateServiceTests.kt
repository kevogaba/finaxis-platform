package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.accounting.AccountingCloseReadiness
import com.finaxis.platform.accounting.CloseReadinessSnapshot
import com.finaxis.platform.accounting.PeriodCloseReadinessSnapshot
import com.finaxis.platform.accounting.PostingPeriodAvailability
import com.finaxis.platform.accounting.RetainedEarningsReadiness
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.persistence.TransactionLockBound
import com.finaxis.platform.common.transitions.TransitionEvent
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.common.web.api.InvalidPageRequestException
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayGate
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayOverrideSwitch
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayRecorder
import com.finaxis.platform.lifecycle.application.dayend.EndOfDaySecondPerson
import com.finaxis.platform.lifecycle.application.dayend.FakeDayEndChecks
import com.finaxis.platform.lifecycle.application.dayend.FakeEndOfDayOverrides
import com.finaxis.platform.lifecycle.application.dayend.FakeEndOfDaySwitch
import com.finaxis.platform.lifecycle.domain.BusinessDateLeft
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.PessimisticLockingFailureException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Deliberately not [BusinessDateProperties.DEFAULT_BUSINESS_DATE_LOCK_TIMEOUT]. */
private val CONFIGURED_LOCK_TIMEOUT: Duration = Duration.ofSeconds(3)

// One service, one fake set: the cases share them, and splitting would copy the fixtures.
@Suppress("LargeClass")
class BusinessDateServiceTests {
    private val lifecycleStore = FakeOrganisationLifecycleStoreForBusinessDate()
    private val businessDateStore = FakeBusinessDateStore()
    private val historyStore = FakeBusinessDateHistoryStore()
    private val guard = FakePermissionGuardForBusinessDate()
    private val auditEvents = RecordingAuditRepositoryForBusinessDate()
    private val clock = Clock.fixed(Instant.parse("2026-07-17T10:15:30Z"), ZoneOffset.UTC)
    private val lockBound = RecordingLockBound()
    private val dailyBalanceBuilds = RecordingDailyBalanceBuilds()
    private val closeReadiness = FakeCloseReadiness()
    private val settings = FakeAutoAdvanceSettings()
    private val moduleChecks = FakeDayEndChecks()
    private val overrides = FakeEndOfDayOverrides()
    private val auditService = AuditService(auditEvents, clock)
    private val overrideSwitch = FakeEndOfDaySwitch()
    private val endOfDay =
        EndOfDayGate(
            lifecycleStore,
            closeReadiness,
            listOf(moduleChecks),
            overrides,
            EndOfDaySecondPerson(overrideSwitch, EndOfDayOverrideSwitch()),
            EndOfDayRecorder(auditService),
        )
    private val service =
        BusinessDateService(
            lifecycleStore,
            businessDateStore,
            historyStore,
            guard,
            auditService,
            dailyBalanceBuilds,
            closeReadiness,
            endOfDay,
            settings,
            lockBound,
            BusinessDateProperties(CONFIGURED_LOCK_TIMEOUT),
            clock,
        )

    @Test
    fun `initialize rejects an organisation that is not active`() {
        val organisationId = uuidV7()
        lifecycleStore.states[organisationId] = OrganisationLifecycleState.SUSPENDED

        assertFailsWith<ConflictException> {
            service.initialize(
                InitializeBusinessDateCommand(
                    organisationId,
                    LocalDate.parse("2026-07-15"),
                    uuidV7(),
                ),
            )
        }
    }

    @Test
    fun `initialize rejects a business date that is already initialized`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        assertFailsWith<ConflictException> {
            service.initialize(
                InitializeBusinessDateCommand(
                    organisationId,
                    LocalDate.parse("2026-07-16"),
                    uuidV7(),
                ),
            )
        }
    }

    @Test
    fun `advance rejects an organisation that is not active`() {
        val organisationId = uuidV7()
        lifecycleStore.states[organisationId] = OrganisationLifecycleState.SUSPENDED

        assertFailsWith<ConflictException> {
            service.advance(
                AdvanceBusinessDateCommand(organisationId, LocalDate.parse("2026-07-16"), uuidV7()),
            )
        }
    }

    @Test
    fun `advance requires business-date advance permission`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)
        guard.deny(organisationId, "business_date.advance")

        assertFailsWith<SecurityException> {
            service.advance(
                AdvanceBusinessDateCommand(organisationId, LocalDate.parse("2026-07-16"), actorId),
            )
        }
    }

    @Test
    fun `advance rejects a date that does not move forward`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        assertFailsWith<InvalidOperationException> {
            service.advance(
                AdvanceBusinessDateCommand(organisationId, LocalDate.parse("2026-07-15"), uuidV7()),
            )
        }
    }

    @Test
    fun `advance fails when the row version was concurrently changed`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)
        businessDateStore.advanceSucceeds = false

        assertFailsWith<ConflictException> {
            service.advance(
                AdvanceBusinessDateCommand(organisationId, LocalDate.parse("2026-07-16"), uuidV7()),
            )
        }
    }

    @Test
    fun `advance persists the new date and queues the balances of the day left`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        val result =
            service.advance(
                AdvanceBusinessDateCommand(organisationId, LocalDate.parse("2026-07-16"), actorId),
            )

        assertEquals(LocalDate.parse("2026-07-15"), result.previousBusinessDate)
        assertEquals(LocalDate.parse("2026-07-16"), result.newBusinessDate)
        assertEquals(LocalDate.parse("2026-07-16"), businessDateStore.advancedTo[organisationId])
        // The date LEFT, not the one arrived at. Once the tenant's date has moved past a day, no
        // journal can be recorded against it again, which is what makes the set the projection
        // build enumerates closed rather than still filling.
        assertEquals(
            listOf(organisationId to LocalDate.parse("2026-07-15")),
            dailyBalanceBuilds.scheduled,
        )
    }

    @Test
    fun `a system advance moves one day as the system actor and asks no permission`() {
        val organisationId = activeOrganisation()
        val from = LocalDate.parse("2026-07-15")
        businessDateStore.snapshots[organisationId] = BusinessDateSnapshot(from, "OPEN", 0)
        // A system advance's authority is the tenant's opt-in, not a grant (ADR 0041).
        guard.deny(organisationId, "business_date.advance")

        val outcome = service.advanceAsSystem(organisationId, from, "Scheduled advance")

        assertEquals(ScheduledAdvanceOutcome.ADVANCED, outcome)
        assertEquals(LocalDate.parse("2026-07-16"), businessDateStore.advancedTo[organisationId])
        val audit = auditEvents.saved.single()
        assertEquals("SYSTEM", audit.actorType)
        assertEquals("Scheduled advance", audit.reason)
        assertEquals(SystemActor.ID, historyStore.entries.single().actorId)
        assertEquals(listOf(organisationId to from), dailyBalanceBuilds.scheduled)
        assertEquals(listOf(CONFIGURED_LOCK_TIMEOUT), lockBound.applied)
    }

    @Test
    fun `a system advance skips a date it may not move and writes nothing`() {
        val from = LocalDate.parse("2026-07-15")
        val inactive =
            uuidV7().also {
                lifecycleStore.states[it] =
                    OrganisationLifecycleState.SUSPENDED
            }
        businessDateStore.snapshots[inactive] = BusinessDateSnapshot(from, "OPEN", 0)
        val closing = activeOrganisation()
        businessDateStore.snapshots[closing] = BusinessDateSnapshot(from, "CLOSING", 0)
        val moved = activeOrganisation()
        businessDateStore.snapshots[moved] = BusinessDateSnapshot(from.plusDays(1), "OPEN", 0)
        val raced = activeOrganisation()
        businessDateStore.snapshots[raced] = BusinessDateSnapshot(from, "OPEN", 0)

        assertEquals(
            ScheduledAdvanceOutcome.NOT_ACTIVE,
            service.advanceAsSystem(inactive, from, "r"),
        )
        assertEquals(ScheduledAdvanceOutcome.NOT_OPEN, service.advanceAsSystem(closing, from, "r"))
        assertEquals(ScheduledAdvanceOutcome.MOVED, service.advanceAsSystem(moved, from, "r"))
        businessDateStore.advanceSucceeds = false
        assertEquals(ScheduledAdvanceOutcome.MOVED, service.advanceAsSystem(raced, from, "r"))

        assertEquals(emptyMap(), businessDateStore.advancedTo)
        assertEquals(emptyList(), dailyBalanceBuilds.scheduled)
    }

    @Test
    fun `a system advance stops once the tenant has opted out, under the setting's lock`() {
        val organisationId = activeOrganisation()
        val from = LocalDate.parse("2026-07-15")
        businessDateStore.snapshots[organisationId] = BusinessDateSnapshot(from, "OPEN", 0)
        settings.optedOut += organisationId

        assertEquals(
            ScheduledAdvanceOutcome.NOT_OPTED_IN,
            service.advanceAsSystem(organisationId, from, "r"),
        )
        assertEquals(
            listOf(organisationId to "business_date_auto_advance_enabled"),
            settings.lockedReads,
        )
        assertEquals(emptyMap(), businessDateStore.advancedTo)
        assertEquals(emptyList(), auditEvents.saved)
    }

    @Test
    fun `a system advance waits while a blocking readiness check fails`() {
        val organisationId = activeOrganisation()
        val from = LocalDate.parse("2026-07-15")
        businessDateStore.snapshots[organisationId] = BusinessDateSnapshot(from, "OPEN", 0)
        closeReadiness.snapshot = CloseReadinessSnapshot(1, 0, 0)

        assertEquals(
            ScheduledAdvanceOutcome.NOT_READY,
            service.advanceAsSystem(organisationId, from, "r"),
        )
        assertEquals(emptyMap(), businessDateStore.advancedTo)

        // Advisory checks (a draft journal, a reconciliation break) never hold it back.
        closeReadiness.snapshot = CloseReadinessSnapshot(0, 2, 1)
        assertEquals(
            ScheduledAdvanceOutcome.ADVANCED,
            service.advanceAsSystem(organisationId, from, "r"),
        )
    }

    @Test
    fun `a tenant that has not adopted accounting passes the period check and advances`() {
        // It has not adopted accounting, so there is nothing to protect (#363, #437): readiness
        // says the check is not applied, and the scheduled advance proceeds exactly as before.
        val organisationId = openTenant()
        closeReadiness.availability = PostingPeriodAvailability.NO_CALENDAR

        val check =
            service
                .cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))
                .checks
                .single { it.code == "next_business_date_period_open" }
        val from = LocalDate.parse("2026-07-15")

        assertEquals(CobCheckStatus.PASS, check.status)
        assertTrue(check.detail.contains("not in use"), check.detail)
        assertEquals(
            ScheduledAdvanceOutcome.ADVANCED,
            service.advanceAsSystem(organisationId, from, "r"),
        )
    }

    @Test
    fun `a system advance stops, by name, when the next date has no open period`() {
        val from = LocalDate.parse("2026-07-15")
        val outcomes =
            mapOf(
                PostingPeriodAvailability.MISSING to ScheduledAdvanceOutcome.NEXT_PERIOD_MISSING,
                PostingPeriodAvailability.NOT_YET_OPEN to
                    ScheduledAdvanceOutcome.NEXT_PERIOD_NOT_YET_OPEN,
                PostingPeriodAvailability.CLOSED to ScheduledAdvanceOutcome.NEXT_PERIOD_CLOSED,
            )

        outcomes.forEach { (availability, expected) ->
            val organisationId = activeOrganisation()
            businessDateStore.snapshots[organisationId] = BusinessDateSnapshot(from, "OPEN", 0)
            closeReadiness.availability = availability

            assertEquals(expected, service.advanceAsSystem(organisationId, from, "r"))
            assertEquals(null, businessDateStore.advancedTo[organisationId])
        }

        assertEquals(emptyList(), dailyBalanceBuilds.scheduled)
        assertEquals(
            List(3) { from.plusDays(1) },
            closeReadiness.availabilityAsked,
            "the period asked about is the day the advance would arrive at",
        )
    }

    @Test
    fun `a person moves onto a date with no open period only under an override`() {
        // #582 amends ADR 0038: a readiness finding that blocks stops a person too, unless a second
        // person authorised an override of that day which covers what fails.
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)
        closeReadiness.availability = PostingPeriodAvailability.MISSING
        val command =
            AdvanceBusinessDateCommand(
                organisationId,
                LocalDate.parse("2026-07-16"),
                uuidV7(),
                "Next day",
            )

        val refused = assertFailsWith<ConflictException> { service.advance(command) }
        assertEquals(LifecycleErrorCodes.END_OF_DAY_BLOCKED, refused.code)
        assertTrue("next_business_date_period_open" in refused.safeDetail)
        assertEquals(listOf(LocalDate.parse("2026-07-16")), closeReadiness.availabilityAsked)

        overrides.authorise(
            organisationId,
            LocalDate.parse("2026-07-15"),
            listOf("next_business_date_period_open"),
        )
        assertEquals(LocalDate.parse("2026-07-16"), service.advance(command).newBusinessDate)
    }

    @Test
    fun `a refused advance schedules no daily-balance build`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        assertFailsWith<InvalidOperationException> {
            service.advance(
                AdvanceBusinessDateCommand(
                    organisationId,
                    LocalDate.parse("2026-07-14"),
                    uuidV7(),
                ),
            )
        }

        assertEquals(emptyList(), dailyBalanceBuilds.scheduled)
    }

    @Test
    fun `start COB moves open business date to closing and sets the COB date`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        service.startCob(StartCobCommand(organisationId, actorId))

        assertEquals("CLOSING", businessDateStore.current(organisationId)?.status)
        assertEquals(LocalDate.parse("2026-07-15"), businessDateStore.cobDates[organisationId])
    }

    @Test
    fun `complete COB requires closing status`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        assertFailsWith<ConflictException> {
            service.completeCob(CompleteCobCommand(organisationId, uuidV7()))
        }
    }

    @Test
    fun `complete COB moves closing business date to closed`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "CLOSING", 0)

        service.completeCob(CompleteCobCommand(organisationId, uuidV7()))

        assertEquals("CLOSED", businessDateStore.current(organisationId)?.status)
    }

    @Test
    fun `reopen requires business-date reopen permission`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "CLOSED", 0)
        guard.deny(organisationId, "business_date.reopen")

        assertFailsWith<SecurityException> {
            service.reopen(ReopenBusinessDateCommand(organisationId, actorId))
        }
    }

    @Test
    fun `reopen requires closed status`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        assertFailsWith<ConflictException> {
            service.reopen(ReopenBusinessDateCommand(organisationId, uuidV7()))
        }
    }

    @Test
    fun `reopen moves closed business date to open`() {
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "CLOSED", 0)

        service.reopen(ReopenBusinessDateCommand(organisationId, uuidV7()))

        assertEquals("OPEN", businessDateStore.current(organisationId)?.status)
    }

    @Test
    fun `get requires business-date view permission`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        guard.deny(organisationId, "business_date.view")

        assertFailsWith<SecurityException> {
            service.get(GetBusinessDateQuery(organisationId, actorId))
        }
    }

    @Test
    fun `get returns the current business date snapshot`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 4)

        val view = service.get(GetBusinessDateQuery(organisationId, actorId))

        assertEquals(organisationId, view.organisationId)
        assertEquals(LocalDate.parse("2026-07-15"), view.currentBusinessDate)
        assertEquals("OPEN", view.status)
    }

    @Test
    fun `list history requires business-date view permission`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        guard.deny(organisationId, "business_date.view")

        assertFailsWith<SecurityException> {
            service.listHistory(ListBusinessDateHistoryQuery(organisationId, actorId))
        }
    }

    @Test
    fun `list history delegates to the history store`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        val page = BusinessDateHistoryPage(emptyList(), 7)
        historyStore.listedPage = page

        val result =
            service.listHistory(ListBusinessDateHistoryQuery(organisationId, actorId, 2, 10))

        assertEquals(page, result)
        assertEquals(Triple(organisationId, 2, 10), historyStore.lastListQuery)
    }

    @Test
    fun `list history rejects a negative page`() {
        val organisationId = activeOrganisation()

        assertFailsWith<InvalidPageRequestException> {
            service.listHistory(ListBusinessDateHistoryQuery(organisationId, uuidV7(), page = -1))
        }
    }

    @Test
    fun `list history rejects a zero size`() {
        val organisationId = activeOrganisation()

        assertFailsWith<InvalidPageRequestException> {
            service.listHistory(ListBusinessDateHistoryQuery(organisationId, uuidV7(), size = 0))
        }
    }

    @Test
    fun `list history rejects a size above the maximum`() {
        val organisationId = activeOrganisation()

        assertFailsWith<InvalidPageRequestException> {
            service.listHistory(ListBusinessDateHistoryQuery(organisationId, uuidV7(), size = 101))
        }
    }

    @Test
    fun `readiness needs cob start and reads nothing before it is held`() {
        val organisationId = activeOrganisation()
        guard.deny(organisationId, "cob.start")

        assertFailsWith<SecurityException> {
            service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))
        }
        assertEquals(0, closeReadiness.calls)
    }

    @Test
    fun `readiness of a clean open tenant passes every check`() {
        val organisationId = openTenant()

        val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

        assertEquals(true, view.ready)
        assertEquals("OPEN", view.status)
        assertEquals(
            listOf(
                "business_date_open",
                "organisation_active",
                "manual_journals_pending_approval",
                "manual_journals_draft",
                "reconciliation_breaks",
                "reconciliation_tolerance_matches",
                "next_business_date_period_open",
                "retained_earnings_account_designated",
            ),
            view.checks.map { it.code },
        )
        assertEquals(setOf(CobCheckStatus.PASS), view.checks.map { it.status }.toSet())
        assertEquals(
            listOf(
                CobCheckSeverity.BLOCKING,
                CobCheckSeverity.BLOCKING,
                CobCheckSeverity.BLOCKING,
                CobCheckSeverity.ADVISORY,
                CobCheckSeverity.ADVISORY,
                CobCheckSeverity.ADVISORY,
                CobCheckSeverity.BLOCKING,
                CobCheckSeverity.ADVISORY,
            ),
            view.checks.map { it.severity },
        )
    }

    @Test
    fun `readiness blocks when the next business date has no open period, and names which`() {
        val organisationId = openTenant()

        PostingPeriodAvailability.entries
            .filter {
                it != PostingPeriodAvailability.OPEN && it != PostingPeriodAvailability.NO_CALENDAR
            }.forEach { availability ->
                closeReadiness.availability = availability

                val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

                assertEquals(false, view.ready, "$availability must block readiness")
                val check = view.checks.single { it.code == "next_business_date_period_open" }
                assertEquals(CobCheckSeverity.BLOCKING, check.severity)
                assertEquals(CobCheckStatus.FAIL, check.status)
            }
        // The day after the business date is what is asked, not the business date itself.
        assertTrue(
            closeReadiness.availabilityAsked.all {
                it == LocalDate.parse("2026-07-15").plusDays(1)
            },
        )
    }

    @Test
    fun `a pending approval manual journal blocks readiness with its count`() {
        val organisationId = openTenant()
        closeReadiness.snapshot = CloseReadinessSnapshot(2, 0, 0)

        val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

        assertEquals(false, view.ready)
        val check = view.checks.single { it.code == "manual_journals_pending_approval" }
        assertEquals(CobCheckStatus.FAIL, check.status)
        assertEquals(2L, check.count)
    }

    @Test
    fun `draft journals and reconciliation breaks only warn`() {
        val organisationId = openTenant()
        closeReadiness.snapshot = CloseReadinessSnapshot(0, 3, 1)

        val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

        assertEquals(true, view.ready)
        val draft = view.checks.single { it.code == "manual_journals_draft" }
        assertEquals(CobCheckStatus.WARN, draft.status)
        assertEquals(3L, draft.count)
        val breaks = view.checks.single { it.code == "reconciliation_breaks" }
        assertEquals(CobCheckStatus.WARN, breaks.status)
        assertEquals(1L, breaks.count)
    }

    @Test
    fun `a latest run that matched only within a tolerance warns with its count`() {
        val organisationId = openTenant()
        closeReadiness.snapshot = CloseReadinessSnapshot(0, 0, 0, latestToleranceMatchedRuns = 2)

        val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

        assertEquals(true, view.ready, "a tolerance match is advice, never a block")
        val check = view.checks.single { it.code == "reconciliation_tolerance_matches" }
        assertEquals(CobCheckSeverity.ADVISORY, check.severity)
        assertEquals(CobCheckStatus.WARN, check.status)
        assertEquals(2L, check.count)
        assertEquals(
            CobCheckStatus.PASS,
            view.checks.single { it.code == "reconciliation_breaks" }.status,
        )
    }

    @Test
    fun `a year due to close with no retained-earnings account only warns`() {
        val organisationId = openTenant()
        closeReadiness.retainedEarnings = RetainedEarningsReadiness.MISSING

        val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

        assertEquals(true, view.ready, "the year-end advice is never a block")
        val check = view.checks.single { it.code == "retained_earnings_account_designated" }
        assertEquals(CobCheckSeverity.ADVISORY, check.severity)
        assertEquals(CobCheckStatus.WARN, check.status)
    }

    @Test
    fun `a designated or not yet due retained-earnings account passes`() {
        val organisationId = openTenant()

        RetainedEarningsReadiness.entries
            .filter { it != RetainedEarningsReadiness.MISSING }
            .forEach { readiness ->
                closeReadiness.retainedEarnings = readiness
                val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))
                assertEquals(
                    CobCheckStatus.PASS,
                    view.checks.single { it.code == "retained_earnings_account_designated" }.status,
                )
            }
    }

    @Test
    fun `a business date that is not open blocks readiness`() {
        val organisationId = openTenant()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "CLOSING", 4)

        val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

        assertEquals(false, view.ready)
        assertEquals(
            CobCheckStatus.FAIL,
            view.checks.single { it.code == "business_date_open" }.status,
        )
    }

    @Test
    fun `an organisation that is not active blocks readiness`() {
        val organisationId = openTenant()
        lifecycleStore.states[organisationId] = OrganisationLifecycleState.SUSPENDED

        val view = service.cobReadiness(GetBusinessDateQuery(organisationId, uuidV7()))

        assertEquals(false, view.ready)
        assertEquals(
            CobCheckStatus.FAIL,
            view.checks.single { it.code == "organisation_active" }.status,
        )
    }

    @Test
    fun `every mutation appends one history entry with its event type`() {
        val organisationId = activeOrganisation()
        val actorId = uuidV7()

        service.initialize(
            InitializeBusinessDateCommand(organisationId, LocalDate.parse("2026-07-15"), actorId),
        )
        service.advance(
            AdvanceBusinessDateCommand(organisationId, LocalDate.parse("2026-07-16"), actorId),
        )
        service.startCob(StartCobCommand(organisationId, actorId))
        service.completeCob(CompleteCobCommand(organisationId, actorId))
        service.reopen(ReopenBusinessDateCommand(organisationId, actorId))

        assertEquals(
            listOf("INITIALIZED", "ADVANCED", "COB_STARTED", "COB_COMPLETED", "REOPENED"),
            historyStore.entries.map { it.eventType },
        )
    }

    @Test
    fun `every mutation of the row bounds its wait for in-flight postings`() {
        // Issue #125 gave the posting path a shared lock on `business_date`, which made every
        // writer of that row a waiter: correct - a close must not sail past postings already in
        // flight - and unacceptable unbounded, because PostgreSQL queues incoming lock requests
        // behind pending ones, so an administrator stuck here stalls the tenant's whole posting
        // path behind them. `initialize` is excluded on purpose: it inserts a row that does not
        // exist yet, so it has nothing to wait on.
        val organisationId = activeOrganisation()
        val actorId = uuidV7()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)

        service.advance(
            AdvanceBusinessDateCommand(organisationId, LocalDate.parse("2026-07-16"), actorId),
        )
        service.startCob(StartCobCommand(organisationId, actorId))
        service.completeCob(CompleteCobCommand(organisationId, actorId))
        service.reopen(ReopenBusinessDateCommand(organisationId, actorId))

        assertEquals(
            List(4) { CONFIGURED_LOCK_TIMEOUT },
            lockBound.applied,
            "an unbounded wait on the business-date row is an operator request that may never " +
                "return, and a tenant whose postings queue behind it",
        )
    }

    @Test
    fun `a lock wait that expires becomes the retryable business-date code`() {
        // The other half of the bound: applying it is worth nothing if the expiry it produces
        // reaches the caller as an uncategorised 500. `CannotAcquireLockException` is what Spring
        // raises for PostgreSQL's 55P03 - `JooqBusinessDateLockTimeoutIntegrationTests` proves that
        // against a real database - and this proves the service turns it into the code
        // `docs/api/foundation-api.md` advertises.
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)
        businessDateStore.lockWaitExpires = true

        val failure =
            assertFailsWith<ConflictException> {
                service.startCob(StartCobCommand(organisationId, uuidV7()))
            }

        assertEquals(LifecycleErrorCodes.BUSINESS_DATE_LOCK_TIMEOUT, failure.code)
    }

    @Test
    fun `a serialization failure is not mistaken for a lock-wait expiry`() {
        // 40001 and 55P03 are different decisions and only one is this method's to name. Catching
        // the supertype would swallow a serialization abort into a bounded-wait message, which is
        // the shape ADR 0025 records as the reason accounting matches on the supertype *there* and
        // not here.
        val organisationId = activeOrganisation()
        businessDateStore.snapshots[organisationId] =
            BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 0)
        businessDateStore.serializationFails = true

        val failure =
            assertFailsWith<PessimisticLockingFailureException> {
                service.startCob(StartCobCommand(organisationId, uuidV7()))
            }
        assertFalse(
            failure is CannotAcquireLockException,
            "a serialization abort must not be the lock-wait type this method names",
        )
    }

    private fun openTenant(): UUID =
        activeOrganisation().also {
            businessDateStore.snapshots[it] =
                BusinessDateSnapshot(LocalDate.parse("2026-07-15"), "OPEN", 4)
        }

    private fun activeOrganisation(): UUID =
        uuidV7().also {
            lifecycleStore.states[it] = OrganisationLifecycleState.ACTIVE
        }
}

private class FakeOrganisationLifecycleStoreForBusinessDate :
    OrganisationLifecycleProvisioningStore {
    val states = mutableMapOf<UUID, OrganisationLifecycleState>()

    override fun lifecycleState(organisationId: UUID): OrganisationLifecycleState? =
        states[organisationId]

    override fun lockOrganisation(organisationId: UUID) = Unit

    override fun lockOrganisationShared(organisationId: UUID) = Unit

    override fun createDraft(command: CreateOrganisationDraftCommand): UUID = uuidV7()

    override fun saveSettings(
        organisationId: UUID,
        settings: List<StoredSetting>,
        actorId: UUID,
    ) = Unit

    override fun hasRequiredMetadata(organisationId: UUID): Boolean = true

    override fun hasAmendedOrganisation(
        organisationId: UUID,
        actorId: UUID,
    ): Boolean = false
}

/**
 * Records the bound every mutation applies before it touches the row.
 *
 * Its own assertion, not a no-op: `SET LOCAL lock_timeout` is the only thing standing between an
 * operator's close-of-business and an unbounded wait behind in-flight postings, and a refactor that
 * dropped the call would otherwise leave every test in this class green.
 */
private class RecordingDailyBalanceBuilds : TransitionEventPublisher {
    val scheduled = mutableListOf<Pair<UUID, LocalDate>>()

    override fun publish(event: TransitionEvent) {
        val left = event as BusinessDateLeft
        scheduled += left.organisationId to left.businessDate
    }
}

private class FakeCloseReadiness : AccountingCloseReadiness {
    var snapshot = CloseReadinessSnapshot(0, 0, 0)
    var calls = 0

    /** What accounting says about the period of every date asked for; the date asked is kept. */
    var availability = PostingPeriodAvailability.OPEN
    val availabilityAsked = mutableListOf<LocalDate>()

    override fun snapshot(organisationId: UUID): CloseReadinessSnapshot {
        calls++
        return snapshot
    }

    override fun periodCloseSnapshot(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
        businessDate: LocalDate,
    ) = PeriodCloseReadinessSnapshot(0, 0)

    override fun postingPeriodAvailability(
        organisationId: UUID,
        date: LocalDate,
    ): PostingPeriodAvailability {
        availabilityAsked += date
        return availability
    }

    /** What accounting says about the year-end close's retained-earnings account. */
    var retainedEarnings = RetainedEarningsReadiness.NOT_DUE

    override fun retainedEarningsReadiness(
        organisationId: UUID,
        businessDate: LocalDate,
    ) = retainedEarnings
}

private class RecordingLockBound : TransactionLockBound {
    val applied = mutableListOf<Duration>()

    override fun applyToCurrentTransaction(timeout: Duration) {
        applied += timeout
    }
}

private class FakeBusinessDateStore : BusinessDateStore {
    val snapshots = mutableMapOf<UUID, BusinessDateSnapshot>()
    val advancedTo = mutableMapOf<UUID, LocalDate>()
    val cobDates = mutableMapOf<UUID, LocalDate>()
    var advanceSucceeds = true

    /** Raises what Spring raises for PostgreSQL's `55P03`, from inside the bounded region. */
    var lockWaitExpires = false

    /** Raises what Spring raises for a statement-level `40001`, which must not be translated. */
    var serializationFails = false

    override fun current(organisationId: UUID): BusinessDateSnapshot? = snapshots[organisationId]

    override fun lockForChange(organisationId: UUID): BusinessDateSnapshot? {
        failTheLock()
        return snapshots[organisationId]
    }

    override fun lockCurrentForPosting(organisationId: UUID): BusinessDateSnapshot? =
        error("only the posting path takes the business-date lock, and it is not under test here")

    override fun advance(
        organisationId: UUID,
        newDate: LocalDate,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean {
        val current = snapshots[organisationId] ?: return false
        if (!advanceSucceeds || current.rowVersion != expectedRowVersion) return false
        snapshots[organisationId] =
            current.copy(
                currentBusinessDate = newDate,
                rowVersion = current.rowVersion + 1,
            )
        advancedTo[organisationId] = newDate
        return true
    }

    override fun initialize(
        organisationId: UUID,
        initialDate: LocalDate,
        actorId: UUID,
    ): Boolean {
        if (snapshots.containsKey(organisationId)) return false
        snapshots[organisationId] = BusinessDateSnapshot(initialDate, "OPEN", 0)
        return true
    }

    override fun changeStatus(
        organisationId: UUID,
        newStatus: String,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean {
        val current = snapshots[organisationId] ?: return false
        if (current.rowVersion != expectedRowVersion) return false
        snapshots[organisationId] =
            current.copy(status = newStatus, rowVersion = current.rowVersion + 1)
        return true
    }

    /** A change of the day waits for the row before it reads anything. */
    private fun failTheLock() {
        if (lockWaitExpires) throw CannotAcquireLockException("lock_timeout expired")
        if (serializationFails) throw PessimisticLockingFailureException("could not serialize")
    }

    override fun startCob(
        organisationId: UUID,
        cobDate: LocalDate,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean {
        val current = snapshots[organisationId] ?: return false
        if (current.rowVersion != expectedRowVersion) return false
        snapshots[organisationId] =
            current.copy(status = "CLOSING", rowVersion = current.rowVersion + 1)
        cobDates[organisationId] = cobDate
        return true
    }
}

private class FakeBusinessDateHistoryStore : BusinessDateHistoryStore {
    val entries = mutableListOf<BusinessDateHistoryEntry>()
    var listedPage = BusinessDateHistoryPage(emptyList(), 0)
    var lastListQuery: Triple<UUID, Int, Int>? = null

    override fun append(entry: BusinessDateHistoryEntry) {
        entries.add(entry)
    }

    override fun list(
        organisationId: UUID,
        page: Int,
        size: Int,
    ): BusinessDateHistoryPage {
        lastListQuery = Triple(organisationId, page, size)
        return listedPage
    }
}

private class FakePermissionGuardForBusinessDate : PermissionGuard {
    private val denied = mutableSetOf<Pair<UUID, String>>()

    fun deny(
        organisationId: UUID,
        permissionCode: String,
    ) {
        denied.add(organisationId to permissionCode)
    }

    override fun requirePermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        if (denied.contains(organisationId to permissionCode)) {
            throw SecurityException("Missing permission: $permissionCode")
        }
    }

    override fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        requirePermission(actorId, organisationId, permissionCode)
    }

    override fun requireBranchPermission(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID,
        permissionCode: String,
    ) {
        requirePermission(actorId, organisationId, permissionCode)
    }

    override fun requirePlatformPermission(
        actorId: UUID,
        permissionCode: String,
    ) {
        val platformOrgId = UUID.fromString("00000000-0000-0000-0000-000000000000")
        requirePermission(actorId, platformOrgId, permissionCode)
    }

    override fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): BranchVisibility =
        if (denied.contains(organisationId to permissionCode)) {
            BranchVisibility.Branches(emptySet())
        } else {
            BranchVisibility.AllBranches
        }

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): BranchVisibility = branchVisibility(actorId, organisationId, permissionCode)
}

private class RecordingAuditRepositoryForBusinessDate : AuditEventRepository {
    val saved = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        saved.add(event)
    }
}

/**
 * The opt-in [BusinessDateService.advanceAsSystem] re-reads in each day's transaction: every
 * organisation stores `true` unless it is in [optedOut]. Only [lockedCurrentSetting] is used.
 */
private class FakeAutoAdvanceSettings : OrganisationSettingsStore {
    override fun sharedSettingValue(
        organisationId: UUID,
        key: String,
    ): String? = currentSetting(organisationId, key)?.value

    val optedOut = mutableSetOf<UUID>()
    val lockedReads = mutableListOf<Pair<UUID, String>>()

    override fun lockedCurrentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting? {
        lockedReads += organisationId to key
        return if (organisationId in optedOut) {
            null
        } else {
            StoredSetting(key, "true", "BOOLEAN", false)
        }
    }

    override fun currentSettings(
        organisationId: UUID,
        keys: Set<String>,
    ): Map<String, String> = error("not used")

    override fun updateSettings(
        organisationId: UUID,
        updates: Map<String, String>,
        actorId: UUID,
    ): Unit = error("not used")

    override fun currentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting? = error("not used")

    override fun currentSettingsList(organisationId: UUID): List<StoredSetting> = error("not used")

    override fun upsertSetting(
        organisationId: UUID,
        key: String,
        value: String,
        valueType: String,
        sensitive: Boolean,
        actorId: UUID,
    ): StoredSetting? = error("not used")

    override fun deactivateSetting(
        organisationId: UUID,
        key: String,
        actorId: UUID,
    ): Boolean = error("not used")
}
