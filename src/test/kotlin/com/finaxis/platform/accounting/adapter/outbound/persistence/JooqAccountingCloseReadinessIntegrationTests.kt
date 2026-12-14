package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.AccountingCloseReadiness
import com.finaxis.platform.accounting.CloseReadinessSnapshot
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.PostingPeriodAvailability
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The numbers close-of-business readiness reads from accounting (#168), proved against
 * PostgreSQL: pending-approval and draft manual journals of exactly the asked tenant, the
 * control accounts whose **latest** reconciliation run is a `BREAK`, so a break a later run
 * superseded never counts, and those whose latest run `MATCHED` only within a tolerance (#362).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqAccountingCloseReadinessIntegrationTests(
    private val readiness: AccountingCloseReadiness,
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a tenant with no accounting data reports three zeros`() {
        val tenant = fixture.createTenant("close-empty")

        assertEquals(CloseReadinessSnapshot(0L, 0L, 0L), readiness.snapshot(tenant.organisationId))
    }

    @Test
    fun `manual journals are counted by status for the asked tenant only`() {
        val tenant = fixture.createTenant("close-journals")
        val other = fixture.createTenant("close-journals-other")
        repeat(3) { insertManualJournal(tenant.organisationId, "PENDING_APPROVAL") }
        repeat(2) { insertManualJournal(tenant.organisationId, "DRAFT") }
        insertManualJournal(tenant.organisationId, "CANCELLED")
        insertManualJournal(other.organisationId, "PENDING_APPROVAL")
        insertManualJournal(other.organisationId, "DRAFT")

        assertEquals(CloseReadinessSnapshot(3L, 2L, 0L), readiness.snapshot(tenant.organisationId))
        assertEquals(CloseReadinessSnapshot(1L, 1L, 0L), readiness.snapshot(other.organisationId))
    }

    @Test
    fun `only the latest run of each control account can be a break`() {
        val tenant = fixture.createTenant("close-breaks")
        val other = fixture.createTenant("close-breaks-other")
        val superseded =
            control(tenant.organisationId, "2100", ControlSubledgerKind.SAVINGS_DEPOSITS)
        val broken = control(tenant.organisationId, "2200", ControlSubledgerKind.SHARE_CAPITAL)
        val resolved = control(tenant.organisationId, "2300", ControlSubledgerKind.LOAN_PRINCIPAL)
        val foreign = control(other.organisationId, "2100", ControlSubledgerKind.SAVINGS_DEPOSITS)

        run(tenant.organisationId, superseded, 1, "BREAK")
        run(tenant.organisationId, superseded, 2, "MATCHED")
        run(tenant.organisationId, broken, 1, "MATCHED")
        run(tenant.organisationId, broken, 2, "BREAK")
        // A break marked RESOLVED is no longer a BREAK run at all.
        val resolvedRun = run(tenant.organisationId, resolved, 1, "BREAK")
        dsl
            .update(CONTROL_ACCOUNT_RECONCILIATION_RUN)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.STATUS, "RESOLVED")
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.RESOLUTION_REASON, "reversed")
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.RESOLVED_AT, OffsetDateTime.now())
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.RESOLVED_BY, uuidV7())
            .where(CONTROL_ACCOUNT_RECONCILIATION_RUN.ID.eq(resolvedRun))
            .execute()
        run(other.organisationId, foreign, 1, "BREAK")

        assertEquals(1L, readiness.snapshot(tenant.organisationId).latestBreakRuns)
        assertEquals(1L, readiness.snapshot(other.organisationId).latestBreakRuns)
    }

    @Test
    fun `a latest run that matched only within a tolerance is counted, an exact one is not`() {
        val tenant = fixture.createTenant("close-tolerance")
        val other = fixture.createTenant("close-tolerance-other")
        val tolerated =
            control(tenant.organisationId, "2100", ControlSubledgerKind.SAVINGS_DEPOSITS)
        val exact = control(tenant.organisationId, "2200", ControlSubledgerKind.SHARE_CAPITAL)
        val superseded =
            control(tenant.organisationId, "2300", ControlSubledgerKind.LOAN_PRINCIPAL)
        val foreign = control(other.organisationId, "2100", ControlSubledgerKind.SAVINGS_DEPOSITS)

        run(tenant.organisationId, tolerated, 1, "MATCHED", subledger = "-99.5", tolerance = "1")
        run(tenant.organisationId, exact, 1, "MATCHED")
        // A tolerance-matched run a later exact one superseded is no longer the latest evidence.
        run(tenant.organisationId, superseded, 1, "MATCHED", subledger = "-99.5", tolerance = "1")
        run(tenant.organisationId, superseded, 2, "MATCHED")
        run(other.organisationId, foreign, 1, "MATCHED", subledger = "-99.5", tolerance = "1")

        val snapshot = readiness.snapshot(tenant.organisationId)
        assertEquals(1L, snapshot.latestToleranceMatchedRuns)
        assertEquals(0L, snapshot.latestBreakRuns, "a tolerance match is not a break")
        assertEquals(1L, readiness.snapshot(other.organisationId).latestToleranceMatchedRuns)
    }

    @Test
    fun `a run in another scope cannot supersede a break, and each scope is judged on its own`() {
        val tenant = fixture.createTenant("close-scopes")
        val hidden = control(tenant.organisationId, "2100", ControlSubledgerKind.SAVINGS_DEPOSITS)
        val branchBreak = control(tenant.organisationId, "2200", ControlSubledgerKind.SHARE_CAPITAL)
        val twice = control(tenant.organisationId, "2300", ControlSubledgerKind.LOAN_PRINCIPAL)
        val tolerated =
            control(tenant.organisationId, "2400", ControlSubledgerKind.SUSPENSE)

        // RUL-12: a tenant-wide BREAK, then a branch-scoped MATCHED for the same date (a branch
        // with no movements matches itself at zero). It is the newest run, but it proved another
        // scope, so it must not clear the break from the readiness count.
        run(tenant.organisationId, hidden, 2, "BREAK")
        run(tenant.organisationId, hidden, 2, "MATCHED", branchId = tenant.branchId)
        // The converse: a branch-scoped break survives a later tenant-wide match.
        run(tenant.organisationId, branchBreak, 2, "BREAK", branchId = tenant.branchId)
        run(tenant.organisationId, branchBreak, 3, "MATCHED")
        // An account with a break in two scopes is one account, counted once.
        run(tenant.organisationId, twice, 2, "BREAK")
        run(tenant.organisationId, twice, 2, "BREAK", branchId = tenant.branchId)
        // A tolerance-matched run is hidden the same way, and is judged per scope the same way.
        run(
            tenant.organisationId,
            tolerated,
            2,
            "MATCHED",
            subledger = "-99.5",
            tolerance = "1",
        )
        run(tenant.organisationId, tolerated, 2, "MATCHED", branchId = tenant.branchId)

        val snapshot = readiness.snapshot(tenant.organisationId)
        assertEquals(3L, snapshot.latestBreakRuns, "three accounts hold a latest break in a scope")
        assertEquals(1L, snapshot.latestToleranceMatchedRuns)

        // Re-proving the same scope supersedes: the tenant-wide break is answered by a tenant-wide
        // match, and only that account leaves the count.
        run(tenant.organisationId, hidden, 3, "MATCHED")
        assertEquals(2L, readiness.snapshot(tenant.organisationId).latestBreakRuns)
    }

    @Test
    fun `a period's pending count is the journals that would post into it, tenant by tenant`() {
        val tenant = fixture.createTenant("close-period-count")
        val other = fixture.createTenant("close-period-count-other")
        val start = LocalDate.of(2026, 8, 1)
        val end = LocalDate.of(2026, 8, 31)
        val businessDate = LocalDate.of(2026, 9, 1)
        insertManualJournal(tenant.organisationId, "PENDING_APPROVAL", start)
        insertManualJournal(tenant.organisationId, "PENDING_APPROVAL", end)
        // Outside the window, not pending, or somebody else's: none counts.
        insertManualJournal(tenant.organisationId, "PENDING_APPROVAL", start.minusDays(1))
        insertManualJournal(tenant.organisationId, "PENDING_APPROVAL", end.plusDays(1))
        insertManualJournal(tenant.organisationId, "DRAFT", start)
        insertManualJournal(tenant.organisationId, "CANCELLED", start)
        insertManualJournal(other.organisationId, "PENDING_APPROVAL", start)
        // Undated: posts on the business date, which is not in this window.
        insertManualJournal(tenant.organisationId, "PENDING_APPROVAL", null)

        val snapshot =
            readiness.periodCloseSnapshot(tenant.organisationId, start, end, businessDate)

        assertEquals(2L, snapshot.pendingApprovalManualJournals)
        assertEquals(0L, snapshot.latestBreakRuns)
    }

    @Test
    fun `an undated pending journal counts only when the business date is inside the period`() {
        val tenant = fixture.createTenant("close-period-undated")
        val start = LocalDate.of(2026, 8, 1)
        val end = LocalDate.of(2026, 8, 31)
        insertManualJournal(tenant.organisationId, "PENDING_APPROVAL", null)

        fun pending(businessDate: LocalDate) =
            readiness
                .periodCloseSnapshot(tenant.organisationId, start, end, businessDate)
                .pendingApprovalManualJournals

        assertEquals(1L, pending(LocalDate.of(2026, 8, 15)))
        assertEquals(1L, pending(start))
        assertEquals(1L, pending(end))
        assertEquals(0L, pending(end.plusDays(1)))
        assertEquals(0L, pending(start.minusDays(1)))
    }

    @Test
    fun `a period snapshot reports the latest breaks of the tenant`() {
        val tenant = fixture.createTenant("close-period-breaks")
        val account = control(tenant.organisationId, "2100", ControlSubledgerKind.SAVINGS_DEPOSITS)
        run(tenant.organisationId, account, 2, "BREAK")

        val snapshot =
            readiness.periodCloseSnapshot(
                tenant.organisationId,
                LocalDate.of(2026, 8, 1),
                LocalDate.of(2026, 8, 31),
                LocalDate.of(2026, 9, 1),
            )

        assertEquals(1L, snapshot.latestBreakRuns)
    }

    @Test
    fun `the period covering a date is reported as open, not yet open, closed or missing`() {
        val tenant = fixture.createTenant("close-availability")
        val august = LocalDate.of(2026, 8, 15)

        fun availability(date: LocalDate = august) =
            readiness.postingPeriodAvailability(tenant.organisationId, date)

        assertEquals(PostingPeriodAvailability.OPEN, availability())
        assertEquals(PostingPeriodAvailability.OPEN, availability(LocalDate.of(2026, 8, 1)))
        assertEquals(PostingPeriodAvailability.OPEN, availability(LocalDate.of(2026, 8, 31)))
        assertEquals(PostingPeriodAvailability.MISSING, availability(LocalDate.of(2026, 9, 1)))
        assertEquals(PostingPeriodAvailability.MISSING, availability(LocalDate.of(2026, 7, 31)))
        listOf(
            "FUTURE" to PostingPeriodAvailability.NOT_YET_OPEN,
            "CLOSED" to PostingPeriodAvailability.CLOSED,
            "LOCKED" to PostingPeriodAvailability.CLOSED,
        ).forEach { (status, expected) ->
            dsl
                .update(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status)
                .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.fiscalPeriodId))
                .execute()
            assertEquals(expected, availability(), status)
        }
        // Another tenant's calendar is never consulted.
        val other = fixture.createTenant("close-availability-other")
        assertEquals(
            PostingPeriodAvailability.OPEN,
            readiness.postingPeriodAvailability(other.organisationId, august),
        )
    }

    @Test
    fun `no fiscal year means no calendar and a year with no period is a gap`() {
        // The distinction the scheduled advance rests on (#363): a tenant whose calendar is not in
        // use is not protected, one that has a calendar is. A year with no periods is a calendar.
        val noCalendar = fixture.createOrganisation("close-no-calendar")
        val emptyYear = fixture.createOrganisation("close-empty-year")
        val now = OffsetDateTime.now()
        dsl
            .insertInto(ACCOUNTING_FISCAL_YEAR)
            .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, emptyYear)
            .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY2026")
            .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year 2026")
            .set(ACCOUNTING_FISCAL_YEAR.START_DATE, LocalDate.of(2026, 1, 1))
            .set(ACCOUNTING_FISCAL_YEAR.END_DATE, LocalDate.of(2026, 12, 31))
            .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
            .execute()
        val august = LocalDate.of(2026, 8, 15)

        assertEquals(
            PostingPeriodAvailability.NO_CALENDAR,
            readiness.postingPeriodAvailability(noCalendar, august),
        )
        assertEquals(
            PostingPeriodAvailability.MISSING,
            readiness.postingPeriodAvailability(emptyYear, august),
        )
        // Another tenant's calendar never makes this one "have" one.
        val other = fixture.createTenant("close-no-calendar-other")
        assertEquals(
            PostingPeriodAvailability.NO_CALENDAR,
            readiness.postingPeriodAvailability(noCalendar, LocalDate.of(2026, 8, 15)),
        )
        assertEquals(
            PostingPeriodAvailability.OPEN,
            readiness.postingPeriodAvailability(other.organisationId, august),
        )
    }

    @Test
    fun `only an approved chart without a calendar is a gap, anything else is exempt`() {
        // #437: a tenant that has adopted accounting (an ACTIVE or INACTIVE GL account) but has no
        // fiscal year is protected like a calendar gap; a tenant that cannot post yet is exempt.
        val august = LocalDate.of(2026, 8, 15)
        val neither = fixture.createOrganisation("close-neither")
        val draftOnly = fixture.createOrganisation("close-draft-chart")
        val pendingOnly = fixture.createOrganisation("close-pending-chart")
        val cancelledOnly = fixture.createOrganisation("close-cancelled-chart")
        val active = fixture.createOrganisation("close-active-chart")
        val inactiveOnly = fixture.createOrganisation("close-inactive-chart")
        accountWithStatus(draftOnly, "DRAFT")
        accountWithStatus(pendingOnly, "PENDING_APPROVAL")
        accountWithStatus(cancelledOnly, "DRAFT", then = "CANCELLED")
        accountWithStatus(active, "ACTIVE")
        accountWithStatus(inactiveOnly, "INACTIVE")

        listOf(neither, draftOnly, pendingOnly, cancelledOnly).forEach {
            assertEquals(
                PostingPeriodAvailability.NO_CALENDAR,
                readiness.postingPeriodAvailability(it, august),
            )
        }
        listOf(active, inactiveOnly).forEach {
            assertEquals(
                PostingPeriodAvailability.MISSING,
                readiness.postingPeriodAvailability(it, august),
            )
        }
    }

    private fun accountWithStatus(
        organisationId: UUID,
        status: String,
        then: String? = null,
    ) {
        val id = fixture.insertAccount(organisationId, "1000", "ASSET")
        listOfNotNull(status, then).forEach { next ->
            dsl
                .update(
                    GL_ACCOUNT,
                ).set(GL_ACCOUNT.STATUS, next)
                .where(GL_ACCOUNT.ID.eq(id))
                .execute()
        }
    }

    private fun control(
        organisationId: UUID,
        code: String,
        kind: ControlSubledgerKind,
    ): UUID = fixture.insertControlAccount(organisationId, code, "LIABILITY", kind)

    private fun insertManualJournal(
        organisationId: UUID,
        status: String,
        postingDate: LocalDate? = null,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MANUAL_JOURNAL)
            .set(MANUAL_JOURNAL.ORGANISATION_ID, organisationId)
            .set(MANUAL_JOURNAL.TITLE, "Adjustment")
            .set(MANUAL_JOURNAL.NARRATIVE, "Close readiness")
            .set(MANUAL_JOURNAL.STATUS, status)
            .set(MANUAL_JOURNAL.POSTING_DATE, postingDate)
            .set(MANUAL_JOURNAL.CREATED_AT, now)
            .set(MANUAL_JOURNAL.UPDATED_AT, now)
            .execute()
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun run(
        organisationId: UUID,
        accountId: UUID,
        day: Int,
        status: String,
        subledger: String = if (status == "MATCHED") "-100" else "-90",
        tolerance: String = "0",
        branchId: UUID? = null,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(CONTROL_ACCOUNT_RECONCILIATION_RUN)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID, organisationId)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.GL_ACCOUNT_ID, accountId)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.BRANCH_ID, branchId)
            .set(
                CONTROL_ACCOUNT_RECONCILIATION_RUN.CONTROL_SUBLEDGER_KIND,
                dsl
                    .fetchOne(
                        "SELECT control_subledger_kind FROM gl_account WHERE id = ?",
                        accountId,
                    )!!
                    .get(0, String::class.java),
            ).set(CONTROL_ACCOUNT_RECONCILIATION_RUN.AS_OF_DATE, LocalDate.of(2026, 8, day))
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CURRENCY_CODE, "KES")
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.GL_BALANCE, BigDecimal("-100"))
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.SUBLEDGER_BALANCE, BigDecimal(subledger))
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.TOLERANCE, BigDecimal(tolerance))
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.STATUS, status)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.PROVIDER, "test")
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CREATED_AT, now)
            .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.UPDATED_AT, now)
            .returning(CONTROL_ACCOUNT_RECONCILIATION_RUN.ID)
            .fetchOne()!!
            .id!!
    }
}
