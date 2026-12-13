package com.finaxis.platform.lifecycle

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE_HISTORY
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.application.AutoAdvanceCandidate
import com.finaxis.platform.lifecycle.application.AutoAdvanceCandidateStore
import com.finaxis.platform.lifecycle.application.BusinessDateAutoAdvance
import com.finaxis.platform.lifecycle.application.BusinessDateAutoAdvanceProperties
import com.finaxis.platform.lifecycle.application.BusinessDateAutoAdvanceProperties.Mode
import com.finaxis.platform.lifecycle.application.BusinessDateService
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.domain.TenantSettingValueType
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The scheduled business-date advance (#277, ADR 0041) against PostgreSQL: an opted-in tenant's
 * open date moves one day per transaction to its local date, as the system actor, with the same
 * history and audit a manual advance writes; a tenant that has not opted in, a date that is not
 * open, the per-run cap and the OFF and DRY_RUN modes all hold it back.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BusinessDateAutoAdvanceIntegrationTests(
    private val dsl: DSLContext,
    private val candidates: AutoAdvanceCandidateStore,
    private val businessDates: BusinessDateService,
    private val settings: OrganisationSettingsStore,
    private val transactions: TransactionTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `an opted-in tenant is advanced a day at a time to its local date as the system`() {
        val organisationId = tenantOn(START, optedIn = true)

        autoAdvance(Mode.ON).run()

        assertEquals(LOCAL_TODAY, businessDate(organisationId))
        val history =
            dsl
                .select(BUSINESS_DATE_HISTORY.TO_BUSINESS_DATE, BUSINESS_DATE_HISTORY.ACTOR_ID)
                .from(BUSINESS_DATE_HISTORY)
                .where(BUSINESS_DATE_HISTORY.ORGANISATION_ID.eq(organisationId))
                .and(BUSINESS_DATE_HISTORY.EVENT_TYPE.eq("ADVANCED"))
                .orderBy(BUSINESS_DATE_HISTORY.TO_BUSINESS_DATE)
                .fetch { it.value1() to it.value2() }
        assertEquals(
            listOf(START.plusDays(1), START.plusDays(2), LOCAL_TODAY).map { it to SystemActor.ID },
            history,
        )
        assertEquals(
            3,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(organisationId)
                    .and(AUDIT_EVENT.ACTION.eq("business_date.advance"))
                    .and(AUDIT_EVENT.ACTOR_TYPE.eq("SYSTEM")),
            ),
        )

        // The date has reached the local date: the next run has nothing to do.
        autoAdvance(Mode.ON).run()
        assertEquals(LOCAL_TODAY, businessDate(organisationId))
    }

    @Test
    fun `the per-run cap stops a long gap part way and the next run carries on`() {
        val organisationId = tenantOn(START, optedIn = true)

        autoAdvance(Mode.ON, maxSteps = 2).run()
        assertEquals(START.plusDays(2), businessDate(organisationId))

        autoAdvance(Mode.ON, maxSteps = 2).run()
        assertEquals(LOCAL_TODAY, businessDate(organisationId))
    }

    @Test
    fun `a tenant that has not opted in or whose date is not open is left alone`() {
        val notOptedIn = tenantOn(START, optedIn = false)
        val switchedOff = tenantOn(START, optedIn = true)
        setFlag(switchedOff, "false")
        val closing = tenantOn(START, optedIn = true)
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.STATUS, "CLOSING")
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(closing))
            .execute()

        autoAdvance(Mode.ON).run()

        listOf(notOptedIn, switchedOff, closing).forEach {
            assertEquals(START, businessDate(it))
        }
    }

    @Test
    fun `an opt-out committed after the run read its candidates stops the next day`() {
        val organisationId = tenantOn(START, optedIn = true)
        // The run read the tenant while it was opted in; it opts out before the first day moves.
        val stale =
            object : AutoAdvanceCandidateStore by candidates {
                override fun countAutoAdvanceCandidates() = 1

                override fun autoAdvanceCandidates(
                    limit: Int,
                    offset: Int,
                ) = listOf(AutoAdvanceCandidate(organisationId, "Africa/Nairobi", START))
            }
        setFlag(organisationId, "false")

        val run = autoAdvance(Mode.ON, store = stale).run()

        assertEquals(START, businessDate(organisationId))
        assertEquals(mapOf("NOT_OPTED_IN" to 1), run.skipped)
    }

    @Test
    fun `candidates are read in organisation-id windows that cover every tenant`() {
        val opted = List(3) { tenantOn(START, optedIn = true) }
        val total = candidates.countAutoAdvanceCandidates()

        val paged = (0 until total).flatMap { candidates.autoAdvanceCandidates(1, it) }

        val ids = paged.map { it.organisationId }
        assertEquals(total, ids.distinct().size, "each window holds different tenants")
        assertEquals(ids.sorted(), ids, "in organisation-id order")
        assertTrue(ids.containsAll(opted))
    }

    @Test
    fun `a tenant with no fiscal calendar is advanced as before and nothing is reported`() {
        // The calendar is not in use, so there is nothing to protect: the next-period check does
        // not apply and the advance proceeds as it did before #363. It is a tenant that has not
        // adopted accounting (or has not set it up yet), not an outage waiting to happen.
        val organisationId = tenantOn(START, optedIn = true)

        val run = autoAdvance(Mode.ON, store = only(organisationId)).run()

        assertEquals(LOCAL_TODAY, businessDate(organisationId))
        assertEquals(emptyMap(), run.skipped)
    }

    @Test
    fun `a tenant with an approved chart of accounts but no calendar is held back, not exempt`() {
        // #437: it has adopted accounting, so the missing calendar is a gap like any other.
        val organisationId = tenantOn(START, optedIn = true)
        JournalSchemaFixture(dsl).insertAccount(organisationId, "1000", "ASSET")

        val run = autoAdvance(Mode.ON, store = only(organisationId)).run()

        assertEquals(START, businessDate(organisationId), "held: no calendar covers the next day")
        assertEquals(1, run.skipped["NEXT_PERIOD_MISSING"])
    }

    @Test
    fun `a tenant with a calendar covering the days is advanced to its local date`() {
        val organisationId = tenantOn(START, optedIn = true)
        period(organisationId, 1, START, START.plusDays(60), "OPEN")

        autoAdvance(Mode.ON).run()

        assertEquals(LOCAL_TODAY, businessDate(organisationId))
    }

    @Test
    fun `a tenant is protected from the run after its calendar exists`() {
        // Before the calendar: not protected, and it moves. After: a calendar that does not cover
        // the next day is the outage the check exists for, so the same tenant is held back, named.
        val organisationId = tenantOn(START, optedIn = true)
        autoAdvance(Mode.ON, maxSteps = 1).run()
        assertEquals(START.plusDays(1), businessDate(organisationId))

        period(organisationId, 1, START, START.plusDays(1), "OPEN")
        val run = autoAdvance(Mode.ON, store = only(organisationId)).run()

        assertEquals(START.plusDays(1), businessDate(organisationId), "held at the period's end")
        assertEquals(1, run.skipped["NEXT_PERIOD_MISSING"])
    }

    @Test
    fun `an advance stops, counted by cause, when the next date has no open period`() {
        // COA-14: a month boundary with no open period is a tenant-wide posting outage at local
        // midnight with nobody present. Each cause is its own outcome so an alert can tell them
        // apart, and each leaves the date where it is.
        val missing = tenantWithoutPeriodAfter(START.plusDays(1), null)
        val future = tenantWithoutPeriodAfter(START.plusDays(1), "FUTURE")
        val closed = tenantWithoutPeriodAfter(START.plusDays(1), "CLOSED")

        val run = autoAdvance(Mode.ON, store = only(missing, future, closed)).run()

        listOf(missing, future, closed).forEach {
            assertEquals(START.plusDays(1), businessDate(it), "stopped at the period's last day")
        }
        assertEquals(1, run.skipped["NEXT_PERIOD_MISSING"])
        assertEquals(1, run.skipped["NEXT_PERIOD_NOT_YET_OPEN"])
        assertEquals(1, run.skipped["NEXT_PERIOD_CLOSED"])
    }

    @Test
    fun `an advance resumes once the next period is opened`() {
        val organisationId = tenantWithoutPeriodAfter(START.plusDays(1), "FUTURE")
        autoAdvance(Mode.ON).run()
        assertEquals(START.plusDays(1), businessDate(organisationId))

        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
            .and(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER.eq(2))
            .execute()
        autoAdvance(Mode.ON).run()

        assertEquals(LOCAL_TODAY, businessDate(organisationId))
    }

    @Test
    fun `off and dry run advance nothing`() {
        val organisationId = tenantOn(START, optedIn = true)

        val off = autoAdvance(Mode.OFF).run()
        val dryRun = autoAdvance(Mode.DRY_RUN).run()

        assertEquals(0, off.advanced)
        assertEquals(Mode.DRY_RUN, dryRun.mode)
        assertEquals(START, businessDate(organisationId))
    }

    @Test
    fun `a dry run consults the periods as the real run does and reports what it would do`() {
        // #394: a dry run used to report every candidate advancing to its local date, whatever the
        // calendar said, so it could not warn of the outage a real run would then stop at. It now
        // asks the same posting-period availability, the no-calendar exemption included, so the
        // two modes agree day for day and cause for cause; only the real run moves a date.
        val noCalendar = tenantOn(START, optedIn = true)
        val covered = tenantOn(START, optedIn = true)
        period(covered, 1, START, START.plusDays(60), "OPEN")
        val missing = tenantWithoutPeriodAfter(START.plusDays(1), null)
        val future = tenantWithoutPeriodAfter(START.plusDays(1), "FUTURE")
        val closed = tenantWithoutPeriodAfter(START.plusDays(1), "CLOSED")
        val store = only(noCalendar, covered, missing, future, closed)

        val dryRun = autoAdvance(Mode.DRY_RUN, store = store).run()
        listOf(noCalendar, covered, missing, future, closed).forEach {
            assertEquals(START, businessDate(it), "a dry run moves no date")
        }
        val real = autoAdvance(Mode.ON, store = store).run()

        assertEquals(
            mapOf(
                "NEXT_PERIOD_MISSING" to 1,
                "NEXT_PERIOD_NOT_YET_OPEN" to 1,
                "NEXT_PERIOD_CLOSED" to 1,
            ),
            real.skipped,
        )
        assertEquals(real.skipped, dryRun.skipped, "the dry run stops where the real run stops")
        assertEquals(real.advanced, dryRun.advanced, "and counts the days the real run moves")
        assertEquals(LOCAL_TODAY, businessDate(noCalendar), "no calendar: not held back")
    }

    @Test
    fun `a run that skips on next_period_missing publishes the blocked gauge for that outcome`() {
        val registry = SimpleMeterRegistry()
        val missing = tenantWithoutPeriodAfter(START.plusDays(1), null)

        autoAdvance(Mode.ON, store = only(missing), registry = registry).run()

        assertEquals(1.0, blockedGauge(registry, "next_period_missing"))
        assertEquals(0.0, blockedGauge(registry, "next_period_not_yet_open"))
        assertEquals(0.0, blockedGauge(registry, "next_period_closed"))
        val ids = registry.find(BLOCKED_ORGANISATIONS).gauges()
        assertEquals(
            setOf("next_period_missing", "next_period_not_yet_open", "next_period_closed"),
            ids.map { it.id.getTag("outcome") }.toSet(),
            "only the period outcomes are meters",
        )
        ids.forEach { gauge ->
            val value = gauge.id.getTag("outcome").orEmpty()
            assertTrue(!UUID_OR_DIGITS.containsMatchIn(value), "no id or number in $value")
        }
    }

    @Test
    fun `a later run with none blocked returns the blocked gauge to zero`() {
        val registry = SimpleMeterRegistry()
        val missing = tenantWithoutPeriodAfter(START.plusDays(1), null)
        val advance = autoAdvance(Mode.ON, store = only(missing), registry = registry)
        advance.run()
        assertEquals(1.0, blockedGauge(registry, "next_period_missing"))

        period(missing, 2, START.plusDays(2), START.plusDays(60), "OPEN")
        val run = advance.run()

        assertEquals(emptyMap(), run.skipped)
        assertEquals(LOCAL_TODAY, businessDate(missing))
        assertEquals(0.0, blockedGauge(registry, "next_period_missing"))
    }

    @Test
    fun `two organisations blocked by the same outcome publish two`() {
        val registry = SimpleMeterRegistry()
        val first = tenantWithoutPeriodAfter(START.plusDays(1), null)
        val second = tenantWithoutPeriodAfter(START.plusDays(1), null)

        autoAdvance(Mode.ON, store = only(first, second), registry = registry).run()

        assertEquals(2.0, blockedGauge(registry, "next_period_missing"))
    }

    @Test
    fun `a disabled run publishes no blocked gauge`() {
        val registry = SimpleMeterRegistry()
        tenantWithoutPeriodAfter(START.plusDays(1), null)

        autoAdvance(Mode.OFF, registry = registry).run()

        assertEquals(emptyList(), registry.find(BLOCKED_ORGANISATIONS).gauges())
    }

    @Test
    fun `a run publishes the epoch second of its clock as the advance last-run gauge, untagged`() {
        val registry = SimpleMeterRegistry()

        autoAdvance(Mode.ON, registry = registry).run()

        val gauge = assertNotNull(lastRunGauge(registry))
        assertEquals(CLOCK.instant().epochSecond.toDouble(), gauge.value())
        assertEquals(emptyList(), gauge.id.tags, "the last-run gauge carries no tags")
        assertEquals("s", gauge.id.baseUnit)
    }

    @Test
    fun `a later run of the same instance moves the advance last-run gauge`() {
        val registry = SimpleMeterRegistry()
        val clock = MovableClock(CLOCK.instant())
        val advance = autoAdvance(Mode.ON, registry = registry, clock = clock)
        advance.run()
        clock.now = CLOCK.instant().plusSeconds(7200)

        advance.run()

        val gauge = assertNotNull(lastRunGauge(registry))
        assertEquals(clock.now.epochSecond.toDouble(), gauge.value())
    }

    @Test
    fun `a dry run publishes the advance last-run gauge as a run of the job`() {
        val registry = SimpleMeterRegistry()

        autoAdvance(Mode.DRY_RUN, registry = registry).run()

        val gauge = assertNotNull(lastRunGauge(registry))
        assertEquals(CLOCK.instant().epochSecond.toDouble(), gauge.value())
    }

    @Test
    fun `a disabled run publishes no advance last-run gauge`() {
        val registry = SimpleMeterRegistry()

        autoAdvance(Mode.OFF, registry = registry).run()

        assertNull(lastRunGauge(registry))
    }

    private fun autoAdvance(
        mode: Mode,
        maxSteps: Int = 7,
        store: AutoAdvanceCandidateStore = candidates,
        registry: MeterRegistry = SimpleMeterRegistry(),
        clock: Clock = CLOCK,
    ) = BusinessDateAutoAdvance(
        store,
        businessDates,
        BusinessDateAutoAdvanceProperties(mode = mode, maxStepsPerRun = maxSteps),
        clock,
        registry,
    )

    /** The held value of the last-run gauge, or null when it is not registered. */
    private fun lastRunGauge(registry: MeterRegistry): Gauge? =
        registry.find(ADVANCE_LAST_RUN).gauge()

    /** The held value of the blocked-advance gauge for [outcome], or null when not registered. */
    private fun blockedGauge(
        registry: MeterRegistry,
        outcome: String,
    ): Double? =
        registry
            .find(BLOCKED_ORGANISATIONS)
            .tag("outcome", outcome)
            .gauge()
            ?.value()

    /**
     * A candidate store that offers only [organisations], as the database holds them now: the
     * database is shared by every test of the class, and the run's counts are global, so a test
     * that asserts them must not be handed another test's tenants.
     */
    private fun only(vararg organisations: UUID) =
        object : AutoAdvanceCandidateStore {
            override fun countAutoAdvanceCandidates() = organisations.size

            override fun autoAdvanceCandidates(
                limit: Int,
                offset: Int,
            ) = organisations
                .drop(offset)
                .take(limit)
                .map {
                    AutoAdvanceCandidate(
                        it,
                        "Africa/Nairobi",
                        requireNotNull(businessDate(it)),
                    )
                }
        }

    /**
     * An ACTIVE tenant in Nairobi whose OPEN business date is [date]. It has **no fiscal
     * calendar**: its accounting calendar is not in use, so the next-period check does not apply to
     * it (#363).
     */
    private fun tenantOn(
        date: LocalDate,
        optedIn: Boolean,
    ): UUID {
        val organisationId = fixture.createActiveOrganisation("auto-advance", seedUser())
        dsl
            .update(ORGANISATION)
            .set(ORGANISATION.TIMEZONE, "Africa/Nairobi")
            .where(ORGANISATION.ID.eq(organisationId))
            .execute()
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .set(BUSINESS_DATE.STATUS, "OPEN")
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .execute()
        if (optedIn) setFlag(organisationId, "true")
        return organisationId
    }

    /** A fiscal period of [organisationId] over `[start, end]`, in a year created on first use. */
    private fun period(
        organisationId: UUID,
        number: Int,
        start: LocalDate,
        end: LocalDate,
        status: String,
    ) {
        val now = OffsetDateTime.now()
        val yearId =
            dsl
                .select(ACCOUNTING_FISCAL_YEAR.ID)
                .from(ACCOUNTING_FISCAL_YEAR)
                .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId))
                .fetchOne(ACCOUNTING_FISCAL_YEAR.ID)
                ?: dsl
                    .insertInto(ACCOUNTING_FISCAL_YEAR)
                    .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, organisationId)
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY2026")
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year 2026")
                    .set(ACCOUNTING_FISCAL_YEAR.START_DATE, LocalDate.parse("2026-01-01"))
                    .set(ACCOUNTING_FISCAL_YEAR.END_DATE, LocalDate.parse("2026-12-31"))
                    .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                    .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                    .returning(ACCOUNTING_FISCAL_YEAR.ID)
                    .fetchOne()!!
                    .id!!
        dsl
            .insertInto(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, organisationId)
            .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, yearId)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, number)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period $number")
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, start)
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, end)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status)
            .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
            .execute()
    }

    /**
     * An opted-in tenant whose open period ends on [lastOpenDay], followed by a second period in
     * [nextStatus] (or none): the advance can reach [lastOpenDay] and no further.
     */
    private fun tenantWithoutPeriodAfter(
        lastOpenDay: LocalDate,
        nextStatus: String?,
    ): UUID {
        val organisationId = tenantOn(START, optedIn = true)
        period(organisationId, 1, START, lastOpenDay, "OPEN")
        if (nextStatus != null) {
            period(organisationId, 2, lastOpenDay.plusDays(1), START.plusDays(60), nextStatus)
        }
        return organisationId
    }

    private fun setFlag(
        organisationId: UUID,
        value: String,
    ) {
        transactions.executeWithoutResult {
            settings.upsertSetting(
                organisationId,
                TenantSettingCatalog.BUSINESS_DATE_AUTO_ADVANCE_KEY,
                value,
                TenantSettingValueType.BOOLEAN.name,
                false,
                SystemActor.ID,
            )
        }
    }

    private fun businessDate(organisationId: UUID): LocalDate? =
        dsl
            .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            .from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE)

    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "auto-advance-$id")
            .set(USER_ACCOUNT.EMAIL, "auto-advance-$id@auto-advance.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Auto Advance Admin")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    /** A clock the test moves between runs of one advance instance. */
    private class MovableClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        val START: LocalDate = LocalDate.parse("2026-11-01")

        /** 22:30 UTC is 01:30 the next day in Nairobi: the local date, not the UTC one, counts. */
        val CLOCK: Clock = Clock.fixed(Instant.parse("2026-11-03T22:30:00Z"), ZoneOffset.UTC)
        val LOCAL_TODAY: LocalDate = LocalDate.parse("2026-11-04")
        const val BLOCKED_ORGANISATIONS = "finaxis.lifecycle.business_date.blocked_organisations"
        const val ADVANCE_LAST_RUN =
            "finaxis.lifecycle.business_date.advance.last_run_epoch_seconds"
        val UUID_OR_DIGITS = Regex("[0-9]|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}")
    }
}
