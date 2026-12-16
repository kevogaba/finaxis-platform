package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityFinding
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityProofSweep
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.reconciliation.JournalProof
import com.finaxis.platform.accounting.application.reconciliation.JournalProofOutcome
import com.finaxis.platform.accounting.application.reconciliation.NumberingCounterState
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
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
        fixture.insertJournalCounter(sound.organisationId, nextValue = 2)
        setBusinessDate(sound, PERIOD_DAY)
        val broken = fixture.createTenant("integrity-broken")
        fixture.insertBalancedJournal(broken)
        journal(broken, creditAmount = SIXTY)
        fixture.insertJournalCounter(broken.organisationId, nextValue = 3)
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
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 2)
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

    @Test
    fun `the scheduled numbering reads agree with the operator queries on a broken sequence`() {
        val tenant = fixture.createTenant("integrity-numbering")
        // 1, 2, 4, 5, 8: 3, then 6 and 7, are missing; the counter claims 9 is next.
        listOf(1L, 2L, 4L, 5L, 8L).forEach {
            fixture.insertBalancedJournal(tenant, entryNumber = it)
        }
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 9)

        assertEquals(
            listOf(Triple(4L, 3L, 1L), Triple(8L, 6L, 2L)),
            store
                .numberingGaps(tenant.organisationId, 1, 8, 100)
                .map { Triple(it.firstEntryAfterGap, it.expectedEntryNumber, it.missingNumbers) },
        )
        assertEquals(
            operator.numberingGaps(tenant.organisationId).map {
                Triple(
                    it["first_entry_after_gap"] as Long,
                    it["expected_entry_number"] as Long,
                    it["missing_numbers"] as Long,
                )
            },
            store
                .numberingGaps(tenant.organisationId, 1, Long.MAX_VALUE, 100)
                .map { Triple(it.firstEntryAfterGap, it.expectedEntryNumber, it.missingNumbers) },
            "the same places the operator file lists",
        )
        assertEquals(
            1,
            store.numberingGaps(tenant.organisationId, 1, 8, 1).size,
            "bounded by its limit",
        )
        assertEquals(
            emptyList(),
            store.numberingGaps(tenant.organisationId, 4, 5, 100),
            "bounded by its window, judged against its own first number",
        )
        // The counter is in step with the highest number here (next 9, highest 8): the sequence's
        // own holes are the gap proof's, the counter proof's quiet.
        assertEquals(NumberingCounterState(8, 9), store.numberingCounter(tenant.organisationId))
        assertTrue(store.numberingCounter(tenant.organisationId).sound)
    }

    @Test
    fun `the counter read finds a missing, lagging and runaway counter, and passes a fresh one`() {
        val missing = fixture.createTenant("integrity-counter-missing")
        repeat(2) { fixture.insertBalancedJournal(missing) }
        assertEquals(NumberingCounterState(2, null), store.numberingCounter(missing.organisationId))
        assertEquals(false, store.numberingCounter(missing.organisationId).sound)
        assertEquals(1, operator.numberingCounter(missing.organisationId).size)

        val lagging = fixture.createTenant("integrity-counter-lagging")
        repeat(2) { fixture.insertBalancedJournal(lagging) }
        fixture.insertJournalCounter(lagging.organisationId, nextValue = 2)
        assertEquals(false, store.numberingCounter(lagging.organisationId).sound)
        assertEquals(1, operator.numberingCounter(lagging.organisationId).size)

        val ahead = fixture.createTenant("integrity-counter-ahead")
        repeat(2) { fixture.insertBalancedJournal(ahead) }
        fixture.insertJournalCounter(ahead.organisationId, nextValue = 9)
        assertEquals(false, store.numberingCounter(ahead.organisationId).sound)

        val fresh = fixture.createTenant("integrity-counter-fresh")
        fixture.insertJournalCounter(fresh.organisationId, nextValue = 1)
        assertEquals(NumberingCounterState(0, 1), store.numberingCounter(fresh.organisationId))
        assertTrue(store.numberingCounter(fresh.organisationId).sound, "nothing posted is sound")
        assertEquals(emptyList(), operator.numberingCounter(fresh.organisationId))
    }

    @Test
    fun `a tenant's proof reports its counter and the gaps in its newest numbers`() {
        val tenant = fixture.createTenant("integrity-numbering-proof")
        listOf(1L, 2L, 4L, 5L, 8L).forEach {
            fixture.insertBalancedJournal(tenant, entryNumber = it)
        }
        setBusinessDate(tenant, PERIOD_DAY)

        fixture.insertJournalCounter(tenant.organisationId, nextValue = 12)
        val broken = proof.prove(tenant.organisationId)
        assertEquals(JournalProofOutcome.SOUND, broken.outcome, "the journals themselves balance")
        assertTrue(broken.numberingCounterUnsound, "$broken")
        assertEquals(2, broken.numberingGaps, "$broken")

        // The control: the same tenant with the counter in step finds no counter finding, and
        // a tenant with a clean sequence finds no gap.
        dsl
            .update(REFERENCE_SEQUENCE)
            .set(REFERENCE_SEQUENCE.NEXT_VALUE, 9L)
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()
        assertEquals(false, proof.prove(tenant.organisationId).numberingCounterUnsound)

        val clean = fixture.createTenant("integrity-numbering-clean")
        repeat(3) { fixture.insertBalancedJournal(clean) }
        fixture.insertJournalCounter(clean.organisationId, nextValue = 4)
        setBusinessDate(clean, PERIOD_DAY)
        assertEquals(JournalProof(JournalProofOutcome.SOUND), proof.prove(clean.organisationId))
    }

    @Test
    fun `a gap older than the newest numbers is not the sweep's to read`() {
        val tenant = fixture.createTenant("integrity-numbering-old-gap")
        listOf(1L, 3L, 4L, 5L).forEach { fixture.insertBalancedJournal(tenant, entryNumber = it) }
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 6)

        assertEquals(1, store.numberingGaps(tenant.organisationId, 1, 5, 100).size)
        assertEquals(
            emptyList(),
            store.numberingGaps(tenant.organisationId, 3, 5, 100),
            "a window of the newest three numbers is consecutive",
        )
    }

    @Test
    fun `the posting-rule window read lists what the operator query lists and nothing sound`() {
        val tenant = fixture.createTenant("integrity-rule-window")
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 1)
        postSoundPostings(tenant)
        assertEquals(
            emptyList(),
            store.postingRuleWindowViolations(tenant.organisationId, MONTH_START, MONTH_END, 100),
            "the control: postings inside their window, and one citing no version",
        )

        val planted = plantOutOfWindowPostings(tenant)

        val scheduled =
            store.postingRuleWindowViolations(tenant.organisationId, MONTH_START, MONTH_END, 100)
        assertEquals(planted, scheduled.map { it.postingRequestId }.toSet())
        assertEquals(
            operator
                .postingRuleVersionWindow(tenant.organisationId, MONTH_START, MONTH_END)
                .map { it["posting_request_id"] as UUID }
                .toSet(),
            scheduled.map { it.postingRequestId }.toSet(),
            "the same postings as the operator file",
        )
    }

    @Test
    fun `the posting-rule window read is bounded by its limit, window and tenant`() {
        val tenant = fixture.createTenant("integrity-rule-window-bounds")
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 1)
        plantOutOfWindowPostings(tenant)

        assertEquals(
            2,
            store
                .postingRuleWindowViolations(tenant.organisationId, MONTH_START, MONTH_END, 2)
                .size,
            "bounded by its limit",
        )
        assertEquals(
            emptyList(),
            store.postingRuleWindowViolations(
                tenant.organisationId,
                PERIOD_DAY.plusDays(1),
                MONTH_END,
                100,
            ),
            "bounded by its window",
        )
        assertEquals(
            emptyList(),
            store.postingRuleWindowViolations(
                fixture.createTenant("integrity-rule-window-other").organisationId,
                MONTH_START,
                MONTH_END,
                100,
            ),
            "and by its tenant",
        )
    }

    @Test
    fun `a tenant's proof counts the postings outside their rule window`() {
        val tenant = fixture.createTenant("integrity-rule-window-proof")
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 1)
        setBusinessDate(tenant, PERIOD_DAY)
        val ended =
            ruleVersion(
                tenant,
                "ENDED",
                "SUPERSEDED",
                PERIOD_DAY.minusDays(20),
                PERIOD_DAY.minusDays(5),
            )
        postedUnder(tenant, ended)
        dsl
            .update(REFERENCE_SEQUENCE)
            .set(REFERENCE_SEQUENCE.NEXT_VALUE, 2L)
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()

        assertEquals(
            JournalProof(JournalProofOutcome.SOUND, postingRuleWindowViolations = 1),
            proof.prove(tenant.organisationId),
        )
    }

    // ---- helpers --------------------------------------------------------------------------------

    /** Three postings inside their window and one citing no version (a reversal, a manual). */
    private fun postSoundPostings(tenant: Tenant) {
        val open = ruleVersion(tenant, "OPEN", "ACTIVE", PERIOD_DAY.minusDays(10), null)
        val closed =
            ruleVersion(tenant, "CLOSED", "SUPERSEDED", PERIOD_DAY.minusDays(10), PERIOD_DAY)
        postedUnder(tenant, open)
        postedUnder(tenant, closed)
        postedUnder(tenant, null)
    }

    /** One posting after its version's window, one citing a draft, one before its version. */
    private fun plantOutOfWindowPostings(tenant: Tenant): Set<UUID> {
        val ended =
            ruleVersion(
                tenant,
                "ENDED",
                "SUPERSEDED",
                PERIOD_DAY.minusDays(20),
                PERIOD_DAY.minusDays(5),
            )
        val draft = ruleVersion(tenant, "DRAFT", "DRAFT", PERIOD_DAY.minusDays(10), null)
        val early = ruleVersion(tenant, "EARLY", "ACTIVE", PERIOD_DAY.plusDays(1), null)
        return setOf(
            postedUnder(tenant, ended),
            postedUnder(tenant, draft),
            postedUnder(tenant, early),
        )
    }

    /** A rule of its own with one version, so no two versions can overlap. */
    private fun ruleVersion(
        tenant: Tenant,
        code: String,
        status: String,
        from: LocalDate,
        to: LocalDate?,
    ): UUID {
        val ruleId =
            dsl
                .insertInto(POSTING_RULE)
                .set(POSTING_RULE.ORGANISATION_ID, tenant.organisationId)
                .set(POSTING_RULE.RULE_CODE, code)
                .set(POSTING_RULE.RULE_NAME, code)
                .set(POSTING_RULE.EVENT_CODE, "EV_$code")
                .set(POSTING_RULE.CREATED_AT, OffsetDateTime.now())
                .set(POSTING_RULE.UPDATED_AT, OffsetDateTime.now())
                .returning(POSTING_RULE.ID)
                .fetchOne()!!
                .id!!
        return dsl
            .insertInto(POSTING_RULE_VERSION)
            .set(POSTING_RULE_VERSION.ORGANISATION_ID, tenant.organisationId)
            .set(POSTING_RULE_VERSION.POSTING_RULE_ID, ruleId)
            .set(POSTING_RULE_VERSION.VERSION_NUMBER, 1)
            .set(POSTING_RULE_VERSION.STATUS, status)
            .set(POSTING_RULE_VERSION.EFFECTIVE_FROM, from)
            .set(POSTING_RULE_VERSION.EFFECTIVE_TO, to)
            .set(POSTING_RULE_VERSION.CREATED_AT, OffsetDateTime.now())
            .set(POSTING_RULE_VERSION.UPDATED_AT, OffsetDateTime.now())
            .returning(POSTING_RULE_VERSION.ID)
            .fetchOne()!!
            .id!!
    }

    /** A balanced journal posted on `PERIOD_DAY` from a posting that cites [versionId]. */
    private fun postedUnder(
        tenant: Tenant,
        versionId: UUID?,
    ): UUID {
        val request =
            fixture.insertPostingRequest(
                tenant.organisationId,
                postingRuleVersionId = versionId,
                postingDate = PERIOD_DAY,
            )
        fixture.inTransaction { journal ->
            val journalId = journal.insertJournalEntry(tenant, postingRequestId = request)
            journal.insertBalancedLines(tenant, journalId)
        }
        return request
    }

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
