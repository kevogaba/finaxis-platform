package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `V71` (#520, ADR 0061 D4, D5, B4, W3; `docs/database/accounting-erd.md`, "opening_balance_batch"
 * and "opening_balance_line") on the context's schema, through the application's own connection,
 * with a violation injected for every rule the three tables add: the batch's status and lifecycle
 * shape, its second-person rule, its reversal fields, the one open batch per tenant, a line's
 * bounds, the one line per account and branch (head office included), the line's currency key, and
 * the application role's grants.
 *
 * Every violating row names exactly one failing rule, so the constraint asserted is the one that
 * fires. The posting references are not real rows: a row that passes its CHECKs but names an
 * unknown posting request fails only on the foreign key, which the positive rows here never reach.
 * The permission catalogue and the entry type are `OpeningBalancePermissionMigrationTests`'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OpeningBalanceSchemaIntegrationTests(
    dsl: DSLContext,
    private val jdbcTemplate: JdbcTemplate,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    // ---- the batch -----------------------------------------------------------------------------

    @Test
    fun `a draft batch is created with its maker, and the status is one of the five states`() {
        val organisationId = chart.createOrganisation("v71-batch-shape")

        val draft = insertBatch(organisationId, status = "DRAFT")
        assertEquals(1L, count("SELECT COUNT(*) FROM opening_balance_batch WHERE id = ?", draft))

        assertViolates("chk_opening_balance_batch_status") {
            insertBatch(chart.createOrganisation("v71-status"), status = "OPEN")
        }
    }

    @Test
    fun `the functional currency is three upper-case letters and the text is bounded`() {
        val organisationId = chart.createOrganisation("v71-batch-text")

        assertViolates("chk_opening_balance_batch_currency") {
            insertBatch(organisationId, currency = "kes")
        }
        assertViolates("chk_opening_balance_batch_description") {
            insertBatch(organisationId, description = "   ")
        }
        assertViolates("chk_opening_balance_batch_description") {
            insertBatch(organisationId, description = "x".repeat(501))
        }
        assertViolates("chk_opening_balance_batch_reason") {
            insertBatch(organisationId, status = "CANCELLED", reason = "")
        }
    }

    @Test
    fun `a submitted batch names its submitter and the time of submission together`() {
        val organisationId = chart.createOrganisation("v71-submission")

        assertViolates("chk_opening_balance_batch_submission") {
            insertBatch(organisationId, status = "PENDING_APPROVAL", submittedBy = MAKER)
        }
        assertViolates("chk_opening_balance_batch_submission") {
            insertBatch(organisationId, status = "PENDING_APPROVAL", submittedAt = true)
        }
        insertBatch(
            organisationId,
            status = "PENDING_APPROVAL",
            submittedBy = MAKER,
            submittedAt = true,
        )
    }

    @Test
    fun `a decision is recorded whole, and the second person is neither maker nor submitter`() {
        val organisationId = chart.createOrganisation("v71-decision")

        assertViolates("chk_opening_balance_batch_decision") {
            insertBatch(organisationId, status = "DRAFT", decidedBy = CHECKER)
        }
        // Posted, decided by the maker who created it: refused by the second-person rule. The
        // posting reference is set, so the posted rule passes and only the second-person rule
        // fails.
        assertViolates("chk_opening_balance_batch_second_actor") {
            insertBatch(
                organisationId,
                status = "POSTED",
                submittedBy = MAKER,
                submittedAt = true,
                decidedBy = MAKER,
                decidedAt = true,
                postingRequestId = uuidV7(),
            )
        }
        // Posted, decided by the submitter: refused as well.
        assertViolates("chk_opening_balance_batch_second_actor") {
            insertBatch(
                organisationId,
                status = "POSTED",
                submittedBy = CHECKER,
                submittedAt = true,
                decidedBy = CHECKER,
                decidedAt = true,
                postingRequestId = uuidV7(),
            )
        }
    }

    @Test
    fun `a posted batch carries its posting request, and a reversed one its reversal`() {
        val organisationId = chart.createOrganisation("v71-posted")

        assertViolates("chk_opening_balance_batch_posted") {
            insertBatch(
                organisationId,
                status = "POSTED",
                submittedBy = MAKER,
                submittedAt = true,
                decidedBy = CHECKER,
                decidedAt = true,
            )
        }
        assertViolates("chk_opening_balance_batch_posted") {
            insertBatch(
                organisationId,
                status = "DRAFT",
                postingRequestId = uuidV7(),
            )
        }
        assertViolates("chk_opening_balance_batch_reversed") {
            insertBatch(
                organisationId,
                status = "REVERSED",
                submittedBy = MAKER,
                submittedAt = true,
                decidedBy = CHECKER,
                decidedAt = true,
                postingRequestId = uuidV7(),
            )
        }
        // The reverser is not the decider: a reversal by the checker who approved is refused.
        assertViolates("chk_opening_balance_batch_reversed") {
            insertBatch(
                organisationId,
                status = "REVERSED",
                submittedBy = MAKER,
                submittedAt = true,
                decidedBy = CHECKER,
                decidedAt = true,
                postingRequestId = uuidV7(),
                reversedBy = CHECKER,
                reversedAt = true,
                reversalPostingRequestId = uuidV7(),
            )
        }
    }

    @Test
    fun `one open batch per tenant, and a cancelled one frees the tenant`() {
        val organisationId = chart.createOrganisation("v71-one-open")
        insertBatch(organisationId, status = "DRAFT")

        assertViolates("uq_opening_balance_batch_open") {
            insertBatch(organisationId, status = "DRAFT")
        }
        assertViolates("uq_opening_balance_batch_open") {
            insertBatch(
                organisationId,
                status = "PENDING_APPROVAL",
                submittedBy = MAKER,
                submittedAt = true,
            )
        }
        // Another tenant has its own, and a cancelled batch does not count.
        insertBatch(chart.createOrganisation("v71-one-open-other"), status = "DRAFT")
        insertBatch(organisationId, status = "CANCELLED")
        insertBatch(organisationId, status = "CANCELLED")
        assertEquals(
            3L,
            count(
                "SELECT COUNT(*) FROM opening_balance_batch WHERE organisation_id = ?",
                organisationId,
            ),
        )
    }

    // ---- the line ------------------------------------------------------------------------------

    @Test
    fun `a line is numbered from one, in one of two directions, with positive amounts`() {
        val organisationId = chart.createOrganisation("v71-line-shape")
        val batch = insertBatch(organisationId)
        val cash = chart.insertAccount(organisationId, "1010", "ASSET")

        assertViolates("chk_opening_balance_line_number") {
            insertLine(organisationId, batch, lineNumber = 0, account = cash)
        }
        assertViolates("chk_opening_balance_line_currency") {
            insertLine(organisationId, batch, lineNumber = 1, account = cash, currency = "kes")
        }
        assertViolates("chk_opening_balance_line_direction") {
            insertLine(organisationId, batch, lineNumber = 1, account = cash, direction = "DEBIT ")
        }
        assertViolates("chk_opening_balance_line_amounts") {
            insertLine(organisationId, batch, lineNumber = 1, account = cash, amount = "0")
        }
        assertViolates("chk_opening_balance_line_amounts") {
            insertLine(organisationId, batch, lineNumber = 1, account = cash, rate = "0")
        }
        assertViolates("chk_opening_balance_line_amounts") {
            insertLine(organisationId, batch, lineNumber = 1, account = cash, functional = "-1")
        }
        assertViolates("chk_opening_balance_line_item_count") {
            insertLine(organisationId, batch, lineNumber = 1, account = cash, itemCount = 0)
        }
        insertLine(organisationId, batch, lineNumber = 1, account = cash, itemCount = 3)
    }

    @Test
    fun `a batch has one line per number and one per account and branch, head office included`() {
        val organisationId = chart.createOrganisation("v71-line-keys")
        val batch = insertBatch(organisationId)
        val cash = chart.insertAccount(organisationId, "1010", "ASSET")
        val payable = chart.insertAccount(organisationId, "2010", "LIABILITY")
        val branch = journals.insertBranch(organisationId, "B1")

        insertLine(organisationId, batch, lineNumber = 1, account = cash)
        assertViolates("uq_opening_balance_line_number") {
            insertLine(organisationId, batch, lineNumber = 1, account = payable)
        }
        // Head office (a null branch) holds one line per account, as a branch does.
        assertViolates("uq_opening_balance_line_account") {
            insertLine(organisationId, batch, lineNumber = 2, account = cash)
        }
        insertLine(organisationId, batch, lineNumber = 2, account = cash, branch = branch)
        assertViolates("uq_opening_balance_line_account") {
            insertLine(organisationId, batch, lineNumber = 3, account = cash, branch = branch)
        }
        insertLine(organisationId, batch, lineNumber = 3, account = payable, branch = branch)
    }

    @Test
    fun `a line is in its account's currency, refused by the key rather than converted`() {
        val organisationId = chart.createOrganisation("v71-line-currency")
        val batch = insertBatch(organisationId)
        val kes = chart.insertAccount(organisationId, "1010", "ASSET")

        assertViolates("fk_opening_balance_line_account") {
            insertLine(organisationId, batch, lineNumber = 1, account = kes, currency = "USD")
        }
        insertLine(organisationId, batch, lineNumber = 1, account = kes)
    }

    @Test
    fun `a line belongs to a batch of its own tenant`() {
        val organisationId = chart.createOrganisation("v71-line-owner")
        val otherBatch = insertBatch(chart.createOrganisation("v71-line-owner-other"))
        val cash = chart.insertAccount(organisationId, "1010", "ASSET")

        assertViolates("fk_opening_balance_line_batch") {
            insertLine(organisationId, otherBatch, lineNumber = 1, account = cash)
        }
    }

    @Test
    fun `the transition log is append-only and names its batch`() {
        val organisationId = chart.createOrganisation("v71-log")
        val batch = insertBatch(organisationId)

        jdbcTemplate.update(
            """
            INSERT INTO opening_balance_batch_transition_log (
                organisation_id, entity_id, transition_name, status_from, status_to,
                created_at, created_by, updated_at, updated_by, metadata_jsonb
            )
            VALUES (?, ?, 'CANCEL', 'DRAFT', 'CANCELLED', NOW(), ?, NOW(), ?, '{}'::jsonb)
            """.trimIndent(),
            organisationId,
            batch,
            MAKER,
            MAKER,
        )
        assertEquals(
            1L,
            count(
                "SELECT COUNT(*) FROM opening_balance_batch_transition_log WHERE entity_id = ?",
                batch,
            ),
        )
        assertViolates("fk_opening_balance_batch_transition_log_batch") {
            jdbcTemplate.update(
                """
                INSERT INTO opening_balance_batch_transition_log (
                    organisation_id, entity_id, transition_name, status_from, status_to,
                    created_at, updated_at
                )
                VALUES (?, ?, 'CANCEL', 'DRAFT', 'CANCELLED', NOW(), NOW())
                """.trimIndent(),
                organisationId,
                uuidV7(),
            )
        }
    }

    // ---- the application role ------------------------------------------------------------------

    @Test
    fun `the application role updates a batch's lifecycle columns, not what identifies it`() {
        assertTrue(privilege("opening_balance_batch", "SELECT"))
        assertTrue(privilege("opening_balance_batch", "INSERT"))
        assertFalse(privilege("opening_balance_batch", "DELETE"))
        assertFalse(privilege("opening_balance_batch", "TRUNCATE"))
        for (column in LIFECYCLE_COLUMNS) {
            assertTrue(columnPrivilege("opening_balance_batch", column), column)
        }
        for (column in IDENTITY_COLUMNS) {
            assertFalse(columnPrivilege("opening_balance_batch", column), column)
        }
    }

    @Test
    fun `the application role deletes a draft's lines, and never updates or deletes the log`() {
        assertTrue(privilege("opening_balance_line", "DELETE"))
        assertFalse(privilege("opening_balance_line", "UPDATE"))
        assertTrue(privilege("opening_balance_batch_transition_log", "INSERT"))
        assertFalse(privilege("opening_balance_batch_transition_log", "UPDATE"))
        assertFalse(privilege("opening_balance_batch_transition_log", "DELETE"))
    }

    // ---- helpers -------------------------------------------------------------------------------

    @Suppress("LongParameterList")
    private fun insertBatch(
        organisationId: UUID,
        status: String = "DRAFT",
        currency: String = "KES",
        description: String? = "Go-live opening",
        reason: String? = null,
        submittedBy: UUID? = null,
        submittedAt: Boolean = false,
        decidedBy: UUID? = null,
        decidedAt: Boolean = false,
        postingRequestId: UUID? = null,
        reversedBy: UUID? = null,
        reversedAt: Boolean = false,
        reversalPostingRequestId: UUID? = null,
    ): UUID =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO opening_balance_batch (
                organisation_id, opening_date, description, functional_currency_code, status,
                status_reason, submitted_by, submitted_at, decided_by, decided_at,
                posting_request_id, reversed_by, reversed_at, reversal_posting_request_id,
                created_at, created_by, updated_at, updated_by
            )
            VALUES (?, DATE '2026-06-30', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), ?, NOW(), ?)
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            description,
            currency,
            status,
            reason,
            submittedBy,
            if (submittedAt) NOW_TS else null,
            decidedBy,
            if (decidedAt) NOW_TS else null,
            postingRequestId,
            reversedBy,
            if (reversedAt) NOW_TS else null,
            reversalPostingRequestId,
            MAKER,
            MAKER,
        )!!

    @Suppress("LongParameterList")
    private fun insertLine(
        organisationId: UUID,
        batch: UUID,
        lineNumber: Int,
        account: UUID,
        branch: UUID? = null,
        currency: String = "KES",
        direction: String = "DEBIT",
        amount: String = "100.000000",
        rate: String = "1",
        functional: String = "100.000000",
        itemCount: Int? = null,
    ): UUID =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO opening_balance_line (
                organisation_id, batch_id, line_number, branch_id, gl_account_id, currency_code,
                direction, amount, exchange_rate, functional_amount, subledger_item_count,
                created_at, updated_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW())
            RETURNING id
            """.trimIndent(),
            UUID::class.java,
            organisationId,
            batch,
            lineNumber,
            branch,
            account,
            currency,
            direction,
            BigDecimal(amount),
            BigDecimal(rate),
            BigDecimal(functional),
            itemCount,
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
        /** Stands for the maker; a sentinel the schema does not know, it has no foreign key. */
        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0520-000000000001")
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0520-000000000002")

        /** The batch columns the application role may update (the runbook's lifecycle set). */
        val LIFECYCLE_COLUMNS =
            listOf(
                "opening_date",
                "description",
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

        /** Who created the batch and when, and its identity: never rewritten. */
        val IDENTITY_COLUMNS = listOf("organisation_id", "created_by", "created_at", "guid")

        /** A timestamp for a column that is set when the flag is true. */
        val NOW_TS: OffsetDateTime = OffsetDateTime.parse("2026-06-30T09:00:00Z")
    }
}
