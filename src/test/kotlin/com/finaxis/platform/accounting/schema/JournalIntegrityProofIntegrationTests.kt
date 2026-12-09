package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityFinding
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityProofSweep
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.reconciliation.JournalProof
import com.finaxis.platform.accounting.application.reconciliation.JournalProofOutcome
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The scheduled journal proof against PostgreSQL (#361): the detector for a journal that does not
 * balance, which the database does not refuse at commit.
 *
 * Two things are shown. First, the sweep's jOOQ query lists **exactly** the journals the operator
 * query `docs/operations/sql/journal-header-vs-lines.sql` lists, with the same columns, against
 * every kind of planted defect, so a scheduled finding and a manual one cannot drift apart. Second,
 * one tenant's scheduled proof finds a planted defect inside its business-date window, ignores one
 * outside it, and passes a sound tenant, each beside a control that would fail if the proof always
 * answered the same.
 *
 * This context's database is shared with other suites that plant defects, so whole-sweep
 * assertions here are lower bounds; the exact counts are the unit tests'. The sweep case runs the
 * journal half alone: the control-account half writes evidence rows another suite's tenant could
 * be counting.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JournalIntegrityProofIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val store: JournalIntegrityStore,
    private val proof: JournalIntegrityScheduledProof,
    private val sweep: JournalIntegrityProofSweep,
    jdbcTemplate: JdbcTemplate,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val operator = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `the scheduled query lists exactly what the operator query lists, column for column`() {
        val tenant = fixture.createTenant("integrity-parity")
        fixture.insertBalancedJournal(tenant)
        val planted =
            setOf(
                journal(tenant, lineAmount = FIVE),
                journal(tenant, creditAmount = SIXTY),
                plant { it.insertJournalEntry(tenant) },
                journal(tenant, lineCount = 3),
                plantDisagreeingLine(tenant),
            )

        val scheduled = store.headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END, 100)
        val manual =
            operator.headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END).map(::row)

        assertEquals(planted, scheduled.map { it.journalEntryId }.toSet(), "the planted, only")
        assertEquals(manual, scheduled.map(::normalised), "the same rows, in the same order")
    }

    @Test
    fun `the scheduled query is bounded by its limit, its window and its tenant`() {
        val tenant = fixture.createTenant("integrity-bounds")
        val other = fixture.createTenant("integrity-bounds-other")
        repeat(3) { journal(tenant, lineAmount = FIVE) }
        journal(other, lineAmount = FIVE)

        assertEquals(
            2,
            store.headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END, 2).size,
        )
        assertEquals(
            3,
            store.headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END, 100).size,
            "another tenant's defect is not this tenant's finding",
        )
        assertEquals(
            emptyList(),
            store.headerVersusLines(
                tenant.organisationId,
                PERIOD_DAY.plusDays(1),
                MONTH_END,
                100,
            ),
            "a journal posted on PERIOD_DAY is outside a window that starts the day after",
        )
    }

    @Test
    fun `a tenant's proof finds an unbalanced journal in its window and passes a sound tenant`() {
        val sound = fixture.createTenant("integrity-sound")
        fixture.insertBalancedJournal(sound)
        setBusinessDate(sound, PERIOD_DAY)
        val broken = fixture.createTenant("integrity-broken")
        fixture.insertBalancedJournal(broken)
        journal(broken, creditAmount = SIXTY)
        setBusinessDate(broken, PERIOD_DAY)

        assertEquals(JournalProof(JournalProofOutcome.SOUND), proof.prove(sound.organisationId))
        assertEquals(
            JournalProof(JournalProofOutcome.UNSOUND, unsoundJournals = 1),
            proof.prove(broken.organisationId),
        )
    }

    @Test
    fun `a defect posted before the window is the close's to catch, not the sweep's`() {
        val tenant = fixture.createTenant("integrity-window")
        journal(tenant, creditAmount = SIXTY)
        setBusinessDate(tenant, PERIOD_DAY.plusDays(AFTER_WINDOW))

        assertEquals(JournalProof(JournalProofOutcome.SOUND), proof.prove(tenant.organisationId))

        // The control: the same ledger, with the business date back inside the window.
        setBusinessDate(tenant, PERIOD_DAY)
        assertEquals(JournalProofOutcome.UNSOUND, proof.prove(tenant.organisationId).outcome)
    }

    @Test
    fun `a tenant with no business date is not eligible`() {
        val tenant = fixture.createTenant("integrity-uninitialised")
        journal(tenant, creditAmount = SIXTY)

        assertEquals(
            JournalProof(JournalProofOutcome.NOT_ELIGIBLE),
            proof.prove(tenant.organisationId),
        )
    }

    @Test
    fun `tenants with a calendar are enumerated in creation order, a new one last`() {
        val first = fixture.createTenant("integrity-order-a").organisationId
        val second = fixture.createTenant("integrity-order-b").organisationId

        val total = store.countOrganisations()
        val all = store.organisations(total, 0)

        assertEquals(total, all.size)
        assertEquals(all.sorted(), all, "organisation_id order, so a window never moves")
        assertTrue(all.indexOf(first) in 0 until all.indexOf(second), "creation order: $all")
        assertEquals(second, all.last(), "the newest tenant joins at the end")
    }

    @Test
    fun `the scheduled sweep reaches a tenant with an unbalanced journal and counts it`() {
        val tenant = fixture.createTenant("integrity-sweep")
        journal(tenant, lineAmount = FIVE)
        setBusinessDate(tenant, PERIOD_DAY)

        val run = sweep.run()

        assertTrue(run.organisations >= 1, "$run")
        assertTrue(run.unsound >= 1, "$run")
        assertTrue(run.unsoundJournals >= 1, "$run")
        assertEquals(
            run.organisations,
            run.sound + run.unsound + run.notEligible + run.failed,
            "each tenant is in exactly one count",
        )
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun setBusinessDate(
        tenant: Tenant,
        date: LocalDate,
    ) {
        dsl
            .insertInto(BUSINESS_DATE)
            .set(BUSINESS_DATE.ORGANISATION_ID, tenant.organisationId)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .set(BUSINESS_DATE.STATUS, "OPEN")
            .onConflict(BUSINESS_DATE.ORGANISATION_ID)
            .doUpdate()
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .execute()
    }

    /** The operator query's row, as the scheduled store's finding, with money at one scale. */
    private fun row(columns: Map<String, Any?>) =
        JournalIntegrityFinding(
            journalEntryId = columns["journal_entry_id"] as UUID,
            entryNumber = columns["entry_number"] as Long,
            postingDate = (columns["posting_date"] as java.sql.Date).toLocalDate(),
            declaredLines = columns["declared_lines"] as Int,
            presentLines = (columns["present_lines"] as Long).toInt(),
            headerDebit = money(columns["header_debit"]),
            headerCredit = money(columns["header_credit"]),
            linesDebit = money(columns["lines_debit"]),
            linesCredit = money(columns["lines_credit"]),
            divergentLines = (columns["divergent_lines"] as Long).toInt(),
        )

    private fun normalised(finding: JournalIntegrityFinding) =
        finding.copy(
            headerDebit = money(finding.headerDebit),
            headerCredit = money(finding.headerCredit),
            linesDebit = money(finding.linesDebit),
            linesCredit = money(finding.linesCredit),
        )

    private fun money(value: Any?): BigDecimal = (value as BigDecimal).setScale(SCALE)

    /**
     * A two-line journal whose header says 100 / 100 and whose lines are written as given, so a
     * smaller [lineAmount] or [creditAmount] is a header that disagrees with its lines, and a
     * [lineCount] above two is a header declaring lines the journal does not hold. Planted with
     * every trigger skipped: since `V46` the application cannot commit one.
     */
    private fun journal(
        tenant: Tenant,
        lineAmount: BigDecimal = HUNDRED,
        creditAmount: BigDecimal = lineAmount,
        lineCount: Int = 2,
    ): UUID =
        plant { planter ->
            val journalId = planter.insertJournalEntry(tenant, lineCount = lineCount)
            planter.insertJournalLine(tenant, journalId, lineNumber = 1, amount = lineAmount)
            planter.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = creditAmount,
            )
            journalId
        }

    private fun <T> plant(block: (JournalSchemaFixture) -> T): T =
        JournalSchemaFixture.plantBypassingTriggers(database.ownerDsl, block)

    /**
     * A journal whose first line sits in another period, planted on the owner's connection with
     * the agreement key bypassed (the application role may not set `session_replication_role`),
     * as a bulk loader or a repair script would.
     */
    private fun plantDisagreeingLine(tenant: Tenant): UUID {
        val nextPeriod = fixture.insertNextPeriod(tenant)
        return database.ownerDsl.transactionResult { configuration ->
            val owner = configuration.dsl()
            val planter = JournalSchemaFixture(owner)
            owner.execute("SET LOCAL session_replication_role = replica")
            val journalId = planter.insertJournalEntry(tenant)
            planter.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 1,
                fiscalPeriodId = nextPeriod,
            )
            planter.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
            )
            journalId
        }
    }

    private companion object {
        const val SCALE = 6
        const val AFTER_WINDOW = 40L

        val HUNDRED: BigDecimal = BigDecimal("100.000000")
        val SIXTY: BigDecimal = BigDecimal("60.000000")
        val FIVE: BigDecimal = BigDecimal("5.000000")

        val MONTH_START: LocalDate = PERIOD_DAY.withDayOfMonth(1)
        val MONTH_END: LocalDate = PERIOD_DAY.withDayOfMonth(PERIOD_DAY.lengthOfMonth())
    }
}
