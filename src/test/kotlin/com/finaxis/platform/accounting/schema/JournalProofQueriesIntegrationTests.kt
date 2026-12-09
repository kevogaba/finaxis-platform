package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The three operator proof queries of issue #360, each shown to **fail** - that is, to return the
 * violation - against a tenant with an injected defect, after returning nothing for a sound one.
 *
 * A proof that has only ever been run against a clean ledger cannot be told from one that always
 * returns nothing, and the "header-versus-lines" proof used to be exactly that: a test that
 * asserted an empty result on a sound ledger and never planted a mismatch. So every scenario here
 * is a pair - a control that must come back empty and a plant that must come back as precisely the
 * planted rows - and the SQL is the text of the files under `docs/operations/sql/` (see
 * [JournalProofQueries]), which is what an operator will run.
 *
 * The scratch database is the one this suite's Spring context owns: empty when it starts, and each
 * scenario writes into a tenant of its own, because the proofs are per tenant.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JournalProofQueriesIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    @Test
    fun `a sound ledger returns nothing from any of the three proofs`() {
        val tenant = fixture.createTenant("proof-sound")
        repeat(JOURNALS) { fixture.insertBalancedJournal(tenant) }
        fixture.insertJournalCounter(tenant.organisationId, nextValue = JOURNALS + 1L)

        assertEquals(emptyList(), headerProof(tenant))
        assertEquals(emptyList(), proofs.numberingCounter(tenant.organisationId))
        assertEquals(emptyList(), proofs.numberingGaps(tenant.organisationId))
        assertEquals(
            JOURNALS,
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId)),
            "the control is a real ledger, so an empty answer means something",
        )
    }

    @Test
    fun `an empty tenant with a fresh counter is sound`() {
        // Zero journals, counter at 1: count 0 = max 0 = next_value - 1. The COALESCE that makes
        // max() of nothing zero is what this pins; without it a new tenant would be a finding.
        val tenant = fixture.createTenant("proof-fresh")
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 1)

        assertEquals(emptyList(), proofs.numberingCounter(tenant.organisationId))
        assertEquals(emptyList(), proofs.numberingGaps(tenant.organisationId))
    }

    @Test
    fun `header versus lines returns each planted disagreement with what it found`() {
        val tenant = fixture.createTenant("proof-header")
        fixture.insertBalancedJournal(tenant)

        val totalsDrift = journal(tenant, lineAmount = FIVE)
        val creditShort = journal(tenant, creditAmount = SIXTY)
        val emptyHeader = plant { it.insertJournalEntry(tenant) }
        val underCount =
            plant { planter ->
                planter.insertJournalEntry(tenant).also { journalId ->
                    planter.insertJournalLine(tenant, journalId, lineNumber = 1)
                }
            }
        val overDeclared = journal(tenant, lineCount = 3)
        val straddling = plantDisagreeingLine(tenant)

        val rows = headerProof(tenant).associateBy { it["journal_entry_id"] as UUID }

        assertEquals(
            setOf(totalsDrift, creditShort, emptyHeader, underCount, overDeclared, straddling),
            rows.keys,
            "exactly the planted journals, and not the sound one",
        )
        assertEquals(
            BigDecimal("5.000000"),
            (rows.getValue(totalsDrift)["lines_debit"] as BigDecimal).setScale(SCALE),
        )
        assertEquals(60L.toBigDecimal().setScale(SCALE), creditsOf(rows.getValue(creditShort)))
        assertEquals(0L, rows.getValue(emptyHeader)["present_lines"])
        assertEquals(1L, rows.getValue(underCount)["present_lines"])
        assertEquals(2, rows.getValue(underCount)["declared_lines"])
        // Its two lines sum exactly to its totals, so only the line count tells it from a sound
        // journal: the clause a proof that compared money alone would miss.
        assertEquals(3, rows.getValue(overDeclared)["declared_lines"])
        assertEquals(2L, rows.getValue(overDeclared)["present_lines"])
        assertEquals(
            1L,
            rows.getValue(straddling)["divergent_lines"],
            "the one line the key would have refused, planted with it bypassed",
        )
        assertEquals(
            emptySet(),
            rows
                .filterKeys { it != straddling }
                .filterValues { it["divergent_lines"] != 0L }
                .keys,
            "no other journal reports a line that disagrees with its header",
        )
    }

    @Test
    fun `header versus lines is bounded by the date window and the tenant`() {
        val tenant = fixture.createTenant("proof-window")
        val other = fixture.createTenant("proof-window-other")
        val planted = journal(tenant, lineAmount = FIVE)
        journal(other, lineAmount = FIVE)

        assertEquals(
            setOf(planted),
            headerProof(tenant).map { it["journal_entry_id"] as UUID }.toSet(),
            "another tenant's defect is not this tenant's finding",
        )
        assertEquals(
            emptyList(),
            proofs.headerVersusLines(
                tenant.organisationId,
                PERIOD_DAY.plusDays(1),
                PERIOD_DAY.plusDays(2),
            ),
            "a journal posted on PERIOD_DAY is outside a window that starts the day after",
        )
        assertEquals(
            1,
            proofs.headerVersusLines(tenant.organisationId, PERIOD_DAY, PERIOD_DAY).size,
            "the window is inclusive at both ends",
        )
    }

    @Test
    fun `the counter proof reports a counter that disagrees with the journals`() {
        val tenant = fixture.createTenant("proof-counter")
        repeat(JOURNALS) { fixture.insertBalancedJournal(tenant) }

        // No counter at all: the tenant's next posting would have nothing to lock.
        val missing = proofs.numberingCounter(tenant.organisationId).single()
        assertEquals(JOURNALS.toLong(), missing["journal_count"])
        assertTrue(missing["counter_next_value"] == null, "no JOURNAL counter row exists")

        // A counter that ran ahead of the journals (a number burned, or one lost to a rollback
        // the design says cannot happen).
        fixture.insertJournalCounter(tenant.organisationId, nextValue = AHEAD)
        val ahead = proofs.numberingCounter(tenant.organisationId).single()
        assertEquals(AHEAD, ahead["counter_next_value"])
        assertEquals(AHEAD - 1, ahead["last_allocated_number"])

        // A counter that fell behind: the next allocation would collide with a number in use.
        setCounter(tenant, JOURNALS.toLong())
        assertEquals(1, proofs.numberingCounter(tenant.organisationId).size)

        // And back in step, so the three are equal and the proof goes quiet again.
        setCounter(tenant, JOURNALS + 1L)
        assertEquals(emptyList(), proofs.numberingCounter(tenant.organisationId))
    }

    @Test
    fun `the gap proof reports where the numbering breaks and how many are missing`() {
        val tenant = fixture.createTenant("proof-gaps")
        // 1, 2, 4, 5, 8: numbers 3, then 6 and 7, are missing.
        listOf(1L, 2L, 4L, 5L, 8L).forEach { number ->
            fixture.insertBalancedJournal(tenant, entryNumber = number)
        }
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 9)

        val gaps = proofs.numberingGaps(tenant.organisationId)

        assertEquals(
            listOf(Triple(4L, 3L, 1L), Triple(8L, 6L, 2L)),
            gaps.map {
                Triple(
                    it["first_entry_after_gap"] as Long,
                    it["expected_entry_number"] as Long,
                    it["missing_numbers"] as Long,
                )
            },
        )
        // The counter proof sees the same ledger from the other side: five journals, highest 8.
        assertEquals(5L, proofs.numberingCounter(tenant.organisationId).single()["journal_count"])
    }

    @Test
    fun `the gap proof reports a sequence that does not start at its first number`() {
        val tenant = fixture.createTenant("proof-first")
        listOf(3L, 4L).forEach { fixture.insertBalancedJournal(tenant, entryNumber = it) }

        val gap = proofs.numberingGaps(tenant.organisationId).single()

        assertEquals(3L, gap["first_entry_after_gap"])
        assertEquals(1L, gap["expected_entry_number"])
        assertEquals(2L, gap["missing_numbers"])
    }

    @Test
    fun `the gap proof is bounded by its window and judges a window by its own first number`() {
        val tenant = fixture.createTenant("proof-window-gaps")
        listOf(1L, 2L, 4L, 5L).forEach { fixture.insertBalancedJournal(tenant, entryNumber = it) }

        assertEquals(
            emptyList(),
            proofs.numberingGaps(tenant.organisationId, from = 1, to = 2),
            "the gap lies outside a window that ends before it",
        )
        assertEquals(
            emptyList(),
            proofs.numberingGaps(tenant.organisationId, from = 4, to = 5),
            "a window starting at 4 expects 4, 5 and finds them",
        )
        assertEquals(
            1,
            proofs.numberingGaps(tenant.organisationId, from = 3, to = 5).size,
            "a window starting at 3 expects 3 and finds 4 first",
        )
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun headerProof(tenant: Tenant) =
        proofs.headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END)

    private fun creditsOf(row: Map<String, Any?>): BigDecimal =
        (row["lines_credit"] as BigDecimal).setScale(SCALE)

    private fun setCounter(
        tenant: Tenant,
        nextValue: Long,
    ) {
        dsl
            .update(REFERENCE_SEQUENCE)
            .set(REFERENCE_SEQUENCE.NEXT_VALUE, nextValue)
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()
    }

    /**
     * A two-line journal whose header says 100 / 100 and whose lines are written as given, so a
     * smaller [lineAmount] or [creditAmount] is a header that disagrees with its lines, and a
     * [lineCount] above two is a header declaring lines the journal does not hold. Planted with
     * the triggers bypassed, because since `V46` such a journal cannot commit any other way.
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

    /** Commits [block] as the owner with every trigger skipped; see `plantBypassingTriggers`. */
    private fun <T> plant(block: (JournalSchemaFixture) -> T): T =
        JournalSchemaFixture.plantBypassingTriggers(database.ownerDsl, block)

    /**
     * A journal whose header and lines agree on money but whose first line sits in another period,
     * written with the agreement key bypassed the way a bulk loader or a repair script run with
     * `session_replication_role = replica` would. The key refuses this row; the proof must still
     * be able to see it, or it could not catch a ledger where the key was ever off.
     */
    private fun plantDisagreeingLine(tenant: Tenant): UUID {
        val nextPeriod = fixture.insertNextPeriod(tenant)
        // On the owner's connection: `session_replication_role` is a superuser's setting, which
        // the application role (V42) may not change. Committed, so the proof below sees it.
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
        const val JOURNALS = 3
        const val SCALE = 6
        const val AHEAD = 40L

        val HUNDRED: BigDecimal = BigDecimal("100.000000")
        val SIXTY: BigDecimal = BigDecimal("60.000000")
        val FIVE: BigDecimal = BigDecimal("5.000000")

        val MONTH_START: LocalDate = PERIOD_DAY.withDayOfMonth(1)
        val MONTH_END: LocalDate = PERIOD_DAY.withDayOfMonth(PERIOD_DAY.lengthOfMonth())
    }
}
