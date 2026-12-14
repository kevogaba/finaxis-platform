package com.finaxis.platform.accounting

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.FiscalCalendarQueryService
import com.finaxis.platform.accounting.application.FiscalCalendarService
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.MaterialiseFiscalYearCommand
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The guards a period close runs under the period's lock (#363, COA-02): the period must have
 * ended, the one before it must be closed, no manual journal may be waiting to post into it, and
 * the books it freezes must balance.
 *
 * Each refusal is a named code and leaves the period `OPEN` with no transition row, so a refused
 * close is observably a close that did not happen.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class FiscalPeriodCloseGuardsIntegrationTests(
    private val lifecycle: FiscalPeriodLifecycleService,
    private val calendar: FiscalCalendarService,
    private val queries: FiscalCalendarQueryService,
    private val periods: FiscalPeriodStateStore,
    private val transactionManager: PlatformTransactionManager,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `a period that has not ended cannot be closed`() {
        val tenant = tenantWithYear("not-ended")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 1, 20))

        val failure = assertFailsWith<ApplicationException> { tenant.close(january) }

        assertEquals("accounting.fiscal_period_not_ended", failure.code)
        tenant.assertUntouched(january)
    }

    @Test
    fun `a close commits its status, log row and audit row together, and a refusal leaves none`() {
        // The close's durable effects as atomicity probes (ADR 0018): the period's status, its
        // transition-log row and its audit row. A refusal moves none of them, a close moves all.
        val tenant = tenantWithYear("atomic")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 1, 20))
        val fixture = FinancialTransactionAtomicityFixture(dsl, transactionManager, tenant.probes())
        val none = mapOf("closed" to 0L, "log[CLOSE]" to 0L, "audit[close]" to 0L)

        assertFailsWith<ApplicationException> {
            fixture.assertLeavesNoTrace(none) { tenant.close(january) }
        }
        tenant.businessDateAt(LocalDate.of(YEAR, 2, 1))
        fixture.assertLeavesNoTrace(
            mapOf("closed" to 1L, "log[CLOSE]" to 1L, "audit[close]" to 1L),
        ) { tenant.close(january) }
    }

    @Test
    fun `a period that ended before the business date closes`() {
        val tenant = tenantWithYear("ended")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 2, 1))

        tenant.close(january)

        assertEquals(FiscalPeriodStatus.CLOSED, tenant.statusOf(january))
    }

    @Test
    fun `a period cannot be closed while the one before it is still open`() {
        val tenant = tenantWithYear("previous-open")
        tenant.open(1)
        val february = tenant.open(2)
        tenant.businessDateAt(LocalDate.of(YEAR, 3, 1))

        val failure = assertFailsWith<ApplicationException> { tenant.close(february) }

        assertEquals("accounting.fiscal_period_previous_not_closed", failure.code)
        tenant.assertUntouched(february)
    }

    @Test
    fun `a manual journal waiting for approval blocks the close of the period it is dated in`() {
        val tenant = tenantWithYear("pending")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 2, 1))
        tenant.manualJournal("PENDING_APPROVAL", LocalDate.of(YEAR, 1, 15))

        val failure = assertFailsWith<ApplicationException> { tenant.close(january) }

        assertEquals("accounting.fiscal_period_pending_manual_journals", failure.code)
        tenant.assertUntouched(january)
    }

    @Test
    fun `a period closes once the one before it is closed or locked, and the first has none`() {
        val tenant = tenantWithYear("previous-closed")
        val january = tenant.open(1)
        val february = tenant.open(2)
        val march = tenant.open(3)
        tenant.businessDateAt(LocalDate.of(YEAR, 4, 1))

        tenant.close(january)
        tenant.close(february)
        tenant.setStatus(february, FiscalPeriodStatus.LOCKED)
        tenant.close(march)

        assertEquals(FiscalPeriodStatus.CLOSED, tenant.statusOf(march))
    }

    @Test
    fun `a period is sequenced after the last period of the year before it`() {
        val tenant = tenantWithYear("across-years")
        withRequestContext {
            calendar.materialiseYear(
                MaterialiseFiscalYearCommand(
                    tenant.organisationId,
                    ADMIN,
                    "FY${YEAR + 1}",
                    "Financial year ${YEAR + 1}",
                    FiscalYearLayout.CalendarMonths(YEAR + 1),
                ),
            )
        }
        val december = tenant.open(12)
        val nextJanuary = tenant.openIn(YEAR + 1, 1)
        tenant.businessDateAt(LocalDate.of(YEAR + 1, 2, 1))

        val failure = assertFailsWith<ApplicationException> { tenant.close(nextJanuary) }
        assertEquals("accounting.fiscal_period_previous_not_closed", failure.code)

        tenant.businessDateAt(LocalDate.of(YEAR + 1, 2, 1))
        // December has its own predecessor, November, still provisioned and never opened.
        tenant.setStatus(december, FiscalPeriodStatus.CLOSED)
        tenant.close(nextJanuary)
        assertEquals(FiscalPeriodStatus.CLOSED, tenant.statusOf(nextJanuary))
    }

    @Test
    fun `only a pending journal that would post into the period blocks its close`() {
        val tenant = tenantWithYear("pending-scope")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 2, 1))
        // Not waiting for a checker, or waiting to post elsewhere: none of these is in the way.
        tenant.manualJournal("DRAFT", LocalDate.of(YEAR, 1, 15))
        tenant.manualJournal("CANCELLED", LocalDate.of(YEAR, 1, 16))
        tenant.manualJournal("PENDING_APPROVAL", LocalDate.of(YEAR, 2, 1))
        tenant.manualJournal("PENDING_APPROVAL", LocalDate.of(YEAR - 1, 12, 31))
        // An undated journal posts on the business date, which is February.
        tenant.manualJournal("PENDING_APPROVAL", null)

        tenant.close(january)

        assertEquals(FiscalPeriodStatus.CLOSED, tenant.statusOf(january))
    }

    @Test
    fun `an undated pending journal blocks a close that overrides the period end`() {
        // Closing before the period's last day leaves the business date inside it, and an undated
        // journal posts on the business date: it would land in the period just closed.
        val tenant = tenantWithYear("pending-undated")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 1, 20))
        tenant.manualJournal("PENDING_APPROVAL", null)

        val failure =
            assertFailsWith<ApplicationException> { tenant.close(january, beforePeriodEnd = true) }

        assertEquals("accounting.fiscal_period_pending_manual_journals", failure.code)
    }

    @Test
    fun `closing before the period ends takes an explicit override and a reason`() {
        val tenant = tenantWithYear("override")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 1, 20))

        val unexplained =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    lifecycle.close(
                        FiscalPeriodStateChangeCommand(january, ADMIN, closeBeforePeriodEnd = true),
                    )
                }
            }
        assertEquals("accounting.fiscal_period_reason_required", unexplained.code)
        tenant.assertUntouched(january)

        tenant.close(january, beforePeriodEnd = true)

        assertEquals(FiscalPeriodStatus.CLOSED, tenant.statusOf(january))
        assertEquals(true, tenant.closeEvidence(january).periodEndOverridden)
        assertEquals(
            listOf(true),
            tenant.auditFacts(january, "periodEndOverridden"),
            "the audit row says the period end was overridden, and nothing more about it",
        )
    }

    @Test
    fun `a close records its proof on the log row and keeps amounts out of the audit row`() {
        val tenant = tenantWithYear("proof")
        val january = tenant.open(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 2, 1))

        tenant.close(january)

        val evidence = tenant.closeEvidence(january)
        assertEquals(LocalDate.of(YEAR, 1, 1), evidence.periodStart)
        assertEquals(LocalDate.of(YEAR, 1, 31), evidence.periodEnd)
        assertEquals(LocalDate.of(YEAR, 2, 1), evidence.businessDate)
        assertEquals(0, evidence.debitTotal.compareTo(evidence.creditTotal))
        assertEquals(false, evidence.periodEndOverridden)
        assertEquals(
            listOf(false),
            tenant.auditFacts(january, "periodEndOverridden"),
        )
        // The audit row names no amount: only the allow-listed facts, never the proof's totals.
        listOf("debitTotal", "creditTotal", "closeProof").forEach { key ->
            assertTrue(tenant.auditFacts(january, key).isEmpty(), "$key must not be in audit")
        }
    }

    @Test
    fun `close evidence is a gated read of one period and is empty until it is closed`() {
        val tenant = tenantWithYear("evidence-read")
        val january = tenant.open(1)

        assertEquals(null, withRequestContext { queries.closeEvidence(january, ADMIN) })
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { queries.closeEvidence(january, STRANGER) }
        }
        assertFailsWith<ApplicationException> {
            withRequestContext {
                queries.closeEvidence(
                    FiscalPeriodKey(tenant.organisationId, UUID.randomUUID()),
                    ADMIN,
                )
            }
        }
    }

    @Test
    fun `a period that is not open cannot be closed, and the guards are not what says so`() {
        val tenant = tenantWithYear("illegal")
        val january = tenant.keyOf(1)
        tenant.businessDateAt(LocalDate.of(YEAR, 2, 1))

        val failure = assertFailsWith<ApplicationException> { tenant.close(january) }

        assertEquals("accounting.fiscal_period_transition_not_allowed", failure.code)
    }

    private fun tenantWithYear(label: String): Tenant {
        val organisationId = tenants.createActiveOrganisation("close-$label", ADMIN)
        withRequestContext {
            calendar.materialiseYear(
                MaterialiseFiscalYearCommand(
                    organisationId,
                    ADMIN,
                    "FY$YEAR",
                    "Financial year $YEAR",
                    FiscalYearLayout.CalendarMonths(YEAR),
                ),
            )
        }
        return Tenant(organisationId)
    }

    /** One tenant with a month-aligned year, and the handful of moves a close scenario makes. */
    private inner class Tenant(
        val organisationId: UUID,
    ) {
        fun open(month: Int): FiscalPeriodKey = openIn(YEAR, month)

        fun openIn(
            year: Int,
            month: Int,
        ): FiscalPeriodKey {
            val key = keyOf(month, year)
            withRequestContext { lifecycle.open(FiscalPeriodStateChangeCommand(key, ADMIN)) }
            return key
        }

        fun close(
            key: FiscalPeriodKey,
            beforePeriodEnd: Boolean = false,
        ) {
            withRequestContext {
                lifecycle.close(
                    FiscalPeriodStateChangeCommand(
                        key,
                        ADMIN,
                        reason = "Month end",
                        closeBeforePeriodEnd = beforePeriodEnd,
                    ),
                )
            }
        }

        fun setStatus(
            key: FiscalPeriodKey,
            status: FiscalPeriodStatus,
        ) {
            dsl
                .update(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status.name)
                .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(key.fiscalPeriodId))
                .execute()
        }

        fun closeEvidence(key: FiscalPeriodKey) =
            requireNotNull(withRequestContext { queries.closeEvidence(key, ADMIN) })

        /** The values the period's audit rows carry under [key], whichever action wrote them. */
        fun auditFacts(
            period: FiscalPeriodKey,
            key: String,
        ): List<Any?> =
            dsl
                .select(AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
                .and(AUDIT_EVENT.ENTITY_ID.eq(period.fiscalPeriodId))
                .and(AUDIT_EVENT.ACTION.eq("fiscal_period.close"))
                .fetch(AUDIT_EVENT.METADATA_JSONB)
                .mapNotNull { ObjectMapper().readTree(it?.data()).get(key) }
                .map { if (it.isBoolean) it.booleanValue() else it.toString() }

        fun businessDateAt(date: LocalDate) {
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
                .set(BUSINESS_DATE.ROW_VERSION, BUSINESS_DATE.ROW_VERSION.plus(1))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                .execute()
        }

        fun manualJournal(
            status: String,
            postingDate: LocalDate?,
        ) {
            val now = OffsetDateTime.now()
            dsl
                .insertInto(MANUAL_JOURNAL)
                .set(MANUAL_JOURNAL.ORGANISATION_ID, organisationId)
                .set(MANUAL_JOURNAL.TITLE, "Adjustment")
                .set(MANUAL_JOURNAL.NARRATIVE, "Close guard")
                .set(MANUAL_JOURNAL.STATUS, status)
                .set(MANUAL_JOURNAL.POSTING_DATE, postingDate)
                .set(MANUAL_JOURNAL.CREATED_AT, now)
                .set(MANUAL_JOURNAL.UPDATED_AT, now)
                .execute()
        }

        fun statusOf(key: FiscalPeriodKey) = requireNotNull(periods.findById(key)).status

        /** The close's three durable effects, counted for this tenant. */
        fun probes(): List<AtomicityProbe> =
            listOf(
                AtomicityProbe("closed") { db ->
                    db
                        .fetchCount(
                            ACCOUNTING_FISCAL_PERIOD,
                            ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID
                                .eq(organisationId)
                                .and(ACCOUNTING_FISCAL_PERIOD.STATUS.eq("CLOSED")),
                        ).toLong()
                },
                AtomicityProbe("log[CLOSE]") { db ->
                    db
                        .fetchCount(
                            FISCAL_PERIOD_TRANSITION_LOG,
                            FISCAL_PERIOD_TRANSITION_LOG.ORGANISATION_ID
                                .eq(organisationId)
                                .and(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME.eq("CLOSE")),
                        ).toLong()
                },
                AtomicityProbe("audit[close]") { db ->
                    db
                        .fetchCount(
                            AUDIT_EVENT,
                            AUDIT_EVENT.ORGANISATION_ID
                                .eq(organisationId)
                                .and(AUDIT_EVENT.ACTION.eq("fiscal_period.close")),
                        ).toLong()
                },
            )

        /** A refused close leaves the period as it was and writes no transition after the open. */
        fun assertUntouched(key: FiscalPeriodKey) {
            assertEquals(FiscalPeriodStatus.OPEN, statusOf(key))
            assertEquals(
                listOf("OPEN"),
                dsl
                    .select(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME)
                    .from(FISCAL_PERIOD_TRANSITION_LOG)
                    .where(FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID.eq(key.fiscalPeriodId))
                    .fetch(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME),
                "a refused close must leave no transition row",
            )
            assertTrue(statusOf(key) == FiscalPeriodStatus.OPEN)
        }

        /** The period of calendar month [month] in the year that starts in January of [year]. */
        fun keyOf(
            month: Int,
            year: Int = YEAR,
        ): FiscalPeriodKey =
            FiscalPeriodKey(
                organisationId,
                requireNotNull(
                    dsl
                        .select(ACCOUNTING_FISCAL_PERIOD.ID)
                        .from(ACCOUNTING_FISCAL_PERIOD)
                        .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
                        .and(ACCOUNTING_FISCAL_PERIOD.START_DATE.eq(LocalDate.of(year, month, 1)))
                        .fetchOne(ACCOUNTING_FISCAL_PERIOD.ID),
                ),
            )
    }

    private companion object {
        const val YEAR = 2027

        /** The `V3` bootstrap administrator: `TENANT_ADMIN` holds every tenant-scope code. */
        val ADMIN: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        /** An actor with no membership anywhere: refused at the permission check. */
        val STRANGER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    }
}
