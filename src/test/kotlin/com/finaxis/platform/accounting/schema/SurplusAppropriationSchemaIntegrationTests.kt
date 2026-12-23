package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `V74` (#524, ADR 0061 D11, W5, A7; `docs/database/accounting-erd.md`, "surplus_appropriation")
 * on the context's schema, through the application's own connection, with a violation injected for
 * every rule the tables and the designation add.
 *
 * Every violating row names exactly one failing rule, so the constraint asserted is the one that
 * fires. A posting request is a real row here, because a `POSTED` appropriation's reference is a
 * foreign key. The permission catalogue is `SurplusAppropriationPermissionMigrationTests`'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SurplusAppropriationSchemaIntegrationTests(
    dsl: DSLContext,
    private val jdbcTemplate: JdbcTemplate,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    // ---- the designation -----------------------------------------------------------------------

    @Test
    fun `the statutory reserve is a postable equity account no manual journal posts to`() {
        val organisationId = chart.createOrganisation("v74-designation")
        val shape = "chk_gl_account_designation_statutory_reserve"

        assertViolates(shape) {
            chart.insertAccount(organisationId, "3100", "ASSET", designation = DESIGNATION)
        }
        assertViolates(shape) {
            chart.insertAccount(
                organisationId,
                "3101",
                "EQUITY",
                usage = "HEADER",
                designation = DESIGNATION,
            )
        }
        assertViolates(shape) {
            chart.insertAccount(
                organisationId,
                "3102",
                "EQUITY",
                contra = true,
                designation = DESIGNATION,
            )
        }
        assertViolates(shape) {
            chart.insertAccount(
                organisationId,
                "3103",
                "EQUITY",
                manualPostingAllowed = true,
                designation = DESIGNATION,
            )
        }
        chart.insertAccount(organisationId, "3104", "EQUITY", designation = DESIGNATION)
        assertViolates("uq_gl_account_designation") {
            chart.insertAccount(organisationId, "3105", "EQUITY", designation = DESIGNATION)
        }
    }

    @Test
    fun `the journal entry type admits APPROPRIATION`() {
        val definition =
            jdbcTemplate.queryForObject(
                """
                SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint
                WHERE conname = 'chk_journal_entry_type' AND convalidated
                """.trimIndent(),
                String::class.java,
            )!!

        assertTrue("'APPROPRIATION'" in definition, definition)
        assertTrue("'OPENING'" in definition, definition)
    }

    // ---- the header ----------------------------------------------------------------------------

    @Test
    fun `a draft is stored, and its status and source are closed sets`() {
        val organisationId = chart.createOrganisation("v74-shape")

        val draft = insert(organisationId)

        assertEquals(1L, count("SELECT COUNT(*) FROM surplus_appropriation WHERE id = ?", draft))
        assertViolates("chk_surplus_appropriation_status") {
            insert(organisationId, status = "OPEN")
        }
        assertViolates("chk_surplus_appropriation_source") {
            insert(organisationId, source = "GUESSED")
        }
        // LEDGER needs the year it read.
        assertViolates("chk_surplus_appropriation_source") {
            insert(organisationId, source = "LEDGER")
        }
    }

    @Test
    fun `the AGM follows the year end, and the posting follows the AGM`() {
        val organisationId = chart.createOrganisation("v74-dates")

        assertViolates("chk_surplus_appropriation_dates") {
            insert(organisationId, agmDate = YEAR_END, postingDate = YEAR_END)
        }
        assertViolates("chk_surplus_appropriation_dates") {
            insert(organisationId, agmDate = AGM, postingDate = AGM.minusDays(1))
        }
        insert(organisationId, agmDate = AGM, postingDate = AGM)
    }

    @Test
    fun `the currency, the percentage and the text are bounded`() {
        val organisationId = chart.createOrganisation("v74-text")

        assertViolates("chk_surplus_appropriation_currency") {
            insert(organisationId, currency = "kes")
        }
        assertViolates("chk_surplus_appropriation_narrative") {
            insert(organisationId, narrative = "  ")
        }
        assertViolates("chk_surplus_appropriation_narrative") {
            insert(organisationId, narrative = "x".repeat(501))
        }
        assertViolates("chk_surplus_appropriation_reason") {
            insert(organisationId, status = "CANCELLED", reason = "")
        }
    }

    @Test
    fun `a submission and a decision are recorded whole, by a second person`() {
        val organisationId = chart.createOrganisation("v74-decision")

        assertViolates("chk_surplus_appropriation_submission") {
            insert(organisationId, status = "PENDING_APPROVAL")
        }
        assertViolates("chk_surplus_appropriation_submission") {
            insert(organisationId, submittedBy = MAKER, submittedAt = false)
        }
        assertViolates("chk_surplus_appropriation_decision") {
            insert(organisationId, decidedBy = CHECKER, decidedAt = false)
        }
        assertViolates("chk_surplus_appropriation_second_actor") {
            posted(organisationId, decidedBy = MAKER)
        }
        assertViolates("chk_surplus_appropriation_second_actor") {
            posted(organisationId, submittedBy = CHECKER)
        }
    }

    @Test
    fun `a posted row carries its posting, version and percentage, and only it does`() {
        val organisationId = chart.createOrganisation("v74-posted")
        val rule = "chk_surplus_appropriation_posted"

        posted(organisationId)
        val other = chart.createOrganisation("v74-posted-other")
        assertViolates(rule) { posted(other, packVersionId = null) }
        assertViolates(rule) { posted(other, percent = null) }
        assertViolates(rule) { insert(other, percent = BigDecimal("20")) }
        assertViolates(rule) { insert(other, packVersionId = seededPackVersion()) }
        assertViolates("chk_surplus_appropriation_percent") {
            posted(other, percent = BigDecimal("101"))
        }
    }

    @Test
    fun `a reversal is recorded whole, by none of the three who made it`() {
        val organisationId = chart.createOrganisation("v74-reversal")
        val rule = "chk_surplus_appropriation_reversed"

        assertViolates(rule) { posted(organisationId, status = "REVERSED") }
        listOf(MAKER, SUBMITTER, CHECKER).forEach { person ->
            assertViolates(rule) {
                posted(organisationId, status = "REVERSED", reversedBy = person)
            }
        }
        posted(organisationId, status = "REVERSED", reversedBy = REVERSER)
    }

    @Test
    fun `a year has one posted appropriation, beside any reversed ones`() {
        val organisationId = chart.createOrganisation("v74-one-posted")
        posted(organisationId, status = "REVERSED", reversedBy = REVERSER)
        posted(organisationId)

        assertViolates("uq_surplus_appropriation_posted") { posted(organisationId) }
        insert(organisationId)
        insert(organisationId)
        posted(chart.createOrganisation("v74-one-posted-other"))
    }

    @Test
    fun `another tenant's year and posting request are refused by the keys`() {
        val organisationId = chart.createOrganisation("v74-tenant")
        val other = chart.createOrganisation("v74-tenant-other")
        val otherYear = chart.insertYear(other)
        val otherRequest = journals.insertPostingRequest(other)

        assertViolates("fk_surplus_appropriation_fiscal_year") {
            insert(organisationId, yearId = otherYear)
        }
        assertViolates("fk_surplus_appropriation_posting_request") {
            posted(organisationId, postingRequestId = otherRequest)
        }
        assertViolates("fk_surplus_appropriation_reversal_posting_request") {
            posted(
                organisationId,
                status = "REVERSED",
                reversedBy = REVERSER,
                reversalPostingRequestId = otherRequest,
            )
        }
    }

    // ---- the line ------------------------------------------------------------------------------

    @Test
    fun `a line is positive, of a known kind, and one statutory line per appropriation`() {
        val organisationId = chart.createOrganisation("v74-line")
        val id = insert(organisationId)
        val reserve = chart.insertAccount(organisationId, "3100", "EQUITY")

        assertViolates("chk_surplus_appropriation_line_number") {
            line(organisationId, id, reserve, number = 0)
        }
        assertViolates("chk_surplus_appropriation_line_kind") {
            line(organisationId, id, reserve, kind = "DIVIDEND")
        }
        assertViolates("chk_surplus_appropriation_line_amount") {
            line(organisationId, id, reserve, amount = BigDecimal.ZERO)
        }
        line(organisationId, id, reserve, number = 1, kind = "STATUTORY_RESERVE")
        assertViolates("uq_surplus_appropriation_line_number") {
            line(organisationId, id, reserve, number = 1)
        }
        assertViolates("uq_surplus_appropriation_line_statutory") {
            line(organisationId, id, reserve, number = 2, kind = "STATUTORY_RESERVE")
        }
        line(organisationId, id, reserve, number = 2)
        line(organisationId, id, reserve, number = 3)
    }

    @Test
    fun `a line names its own tenant's appropriation and account`() {
        val organisationId = chart.createOrganisation("v74-line-tenant")
        val other = chart.createOrganisation("v74-line-tenant-other")
        val id = insert(organisationId)
        val own = chart.insertAccount(organisationId, "3100", "EQUITY")
        val foreign = chart.insertAccount(other, "3100", "EQUITY")

        assertViolates("fk_surplus_appropriation_line_account") {
            line(organisationId, id, foreign)
        }
        assertViolates("fk_surplus_appropriation_line_appropriation") {
            line(other, id, foreign)
        }
        line(organisationId, id, own)
    }

    // ---- the application role ------------------------------------------------------------------

    @Test
    fun `the application role updates a row's lifecycle, never its tenant, currency or maker`() {
        assertTrue(privilege("surplus_appropriation", "SELECT"))
        assertTrue(privilege("surplus_appropriation", "INSERT"))
        assertFalse(privilege("surplus_appropriation", "DELETE"))
        assertFalse(privilege("surplus_appropriation", "TRUNCATE"))
        UPDATABLE.forEach { assertTrue(columnPrivilege("surplus_appropriation", it), it) }
        listOf("organisation_id", "functional_currency_code", "created_by", "created_at", "guid")
            .forEach { assertFalse(columnPrivilege("surplus_appropriation", it), it) }
    }

    @Test
    fun `the application role replaces lines, and the log is append-only`() {
        assertTrue(privilege("surplus_appropriation_line", "INSERT"))
        assertTrue(privilege("surplus_appropriation_line", "DELETE"))
        assertFalse(privilege("surplus_appropriation_line", "UPDATE"))
        assertTrue(privilege("surplus_appropriation_transition_log", "INSERT"))
        assertFalse(privilege("surplus_appropriation_transition_log", "UPDATE"))
        assertFalse(privilege("surplus_appropriation_transition_log", "DELETE"))
    }

    // ---- helpers -------------------------------------------------------------------------------

    @Suppress("LongParameterList")
    private fun insert(
        organisationId: UUID,
        status: String = "DRAFT",
        source: String = "DECLARED",
        yearId: UUID? = null,
        agmDate: LocalDate = AGM,
        postingDate: LocalDate = AGM,
        currency: String = "KES",
        percent: BigDecimal? = null,
        packVersionId: UUID? = null,
        narrative: String? = "Appropriation",
        reason: String? = null,
        submittedBy: UUID? = null,
        submittedAt: Boolean = submittedBy != null,
        decidedBy: UUID? = null,
        decidedAt: Boolean = decidedBy != null,
        postingRequestId: UUID? = null,
        reversedBy: UUID? = null,
        reversalPostingRequestId: UUID? = null,
    ): UUID =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO surplus_appropriation (
                organisation_id, year_end_date, fiscal_year_id, agm_date, posting_date,
                surplus_source, net_surplus, functional_currency_code, minimum_percent,
                pack_version_id, narrative, status, status_reason, submitted_by, submitted_at,
                decided_by, decided_at, posting_request_id, reversed_by, reversed_at,
                reversal_posting_request_id, created_at, created_by, updated_at
            )
            VALUES (?, ?, ?, ?, ?, ?, 100, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), ?,
                NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            YEAR_END,
            yearId,
            agmDate,
            postingDate,
            source,
            currency,
            percent,
            packVersionId,
            narrative,
            status,
            reason,
            submittedBy,
            NOW.takeIf { submittedAt },
            decidedBy,
            NOW.takeIf { decidedAt },
            postingRequestId,
            reversedBy,
            reversedBy?.let { NOW },
            reversalPostingRequestId,
            MAKER,
        )!!

    /** A row that passes every rule as `POSTED` (or `REVERSED`) unless an argument breaks one. */
    @Suppress("LongParameterList")
    private fun posted(
        organisationId: UUID,
        status: String = "POSTED",
        submittedBy: UUID = SUBMITTER,
        decidedBy: UUID = CHECKER,
        percent: BigDecimal? = BigDecimal("20"),
        packVersionId: UUID? = seededPackVersion(),
        postingRequestId: UUID = journals.insertPostingRequest(organisationId),
        reversedBy: UUID? = null,
        reversalPostingRequestId: UUID? =
            reversedBy?.let { journals.insertPostingRequest(organisationId) },
    ): UUID =
        insert(
            organisationId,
            status = status,
            submittedBy = submittedBy,
            decidedBy = decidedBy,
            percent = percent,
            packVersionId = packVersionId,
            postingRequestId = postingRequestId,
            reversedBy = reversedBy,
            reversalPostingRequestId = reversalPostingRequestId,
        )

    @Suppress("LongParameterList")
    private fun line(
        organisationId: UUID,
        appropriationId: UUID,
        accountId: UUID,
        number: Int = 1,
        kind: String = "RESERVE_TRANSFER",
        amount: BigDecimal = BigDecimal.TEN,
    ) {
        jdbcTemplate.update(
            """
            INSERT INTO surplus_appropriation_line (
                organisation_id, appropriation_id, line_number, kind, gl_account_id, amount,
                created_at, updated_at
            )
            VALUES (?, ?, ?, ?, ?, ?, NOW(), NOW())
            """.trimIndent(),
            organisationId,
            appropriationId,
            number,
            kind,
            accountId,
            amount,
        )
    }

    private fun seededPackVersion(): UUID =
        jdbcTemplate.queryForObject(
            "SELECT id FROM regulatory_pack_version ORDER BY id LIMIT 1",
            UUID::class.java,
        )!!

    private fun count(
        sql: String,
        vararg args: Any?,
    ): Long = jdbcTemplate.queryForObject(sql, Long::class.java, *args)!!

    private fun privilege(
        table: String,
        privilege: String,
    ): Boolean =
        jdbcTemplate.queryForObject(
            "SELECT has_table_privilege(current_user, ?, ?)",
            Boolean::class.java,
            "public.$table",
            privilege,
        )!!

    private fun columnPrivilege(
        table: String,
        column: String,
    ): Boolean =
        jdbcTemplate.queryForObject(
            "SELECT has_column_privilege(current_user, ?, ?, 'UPDATE')",
            Boolean::class.java,
            "public.$table",
            column,
        )!!

    private companion object {
        const val DESIGNATION = "STATUTORY_RESERVE"
        val YEAR_END: LocalDate = LocalDate.of(2025, 12, 31)
        val AGM: LocalDate = LocalDate.of(2026, 3, 20)
        val NOW: OffsetDateTime = OffsetDateTime.parse("2026-03-20T09:00:00Z")
        val MAKER: UUID = uuidV7()
        val SUBMITTER: UUID = uuidV7()
        val CHECKER: UUID = uuidV7()
        val REVERSER: UUID = uuidV7()
        val UPDATABLE =
            listOf(
                "year_end_date",
                "fiscal_year_id",
                "agm_date",
                "posting_date",
                "surplus_source",
                "net_surplus",
                "minimum_percent",
                "pack_version_id",
                "narrative",
                "status",
                "status_reason",
                "submitted_by",
                "submitted_at",
                "decided_by",
                "decided_at",
                "posting_request_id",
                "reversed_by",
                "reversed_at",
                "reversal_posting_request_id",
                "updated_at",
                "updated_by",
                "row_version",
            )
    }
}
