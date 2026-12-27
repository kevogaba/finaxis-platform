package com.finaxis.platform.payments.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.TillFixture
import com.finaxis.platform.segregation.ResourceKind
import com.finaxis.platform.segregation.StatementResourceSeeder
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The table and columns `V121` adds (#579; ERD "Exceptions"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ReconciliationSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val ledger = JournalSchemaFixture(dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with a settlement account, a statement of it with one line, and a receipt. */
    private data class Bank(
        val id: UUID,
        val maker: UUID,
        val account: UUID,
        val import: UUID,
        val line: UUID,
        val receipt: UUID,
        val journal: UUID,
    )

    @Test
    fun `an exception is about what its reason says and nothing else`() {
        val at = bank()
        val line = "statement_line_id" to at.line
        val receipt = "receipt_id" to at.receipt
        val import = "statement_import_id" to at.import
        val none = "statement_line_id" to null
        exception(at)
        exception(at, "reason" to "NOT_ON_STATEMENT", none, receipt)
        exception(at, "reason" to "BALANCE_DIFFERS", none, import)
        listOf(
            arrayOf<Pair<String, Any?>>("reason" to "UNEXPLAINED_IN", none),
            arrayOf("reason" to "UNEXPLAINED_OUT", line, receipt),
            arrayOf("reason" to "AMOUNT_DIFFERS", line),
            arrayOf("reason" to "NOT_ON_STATEMENT", line, receipt),
            arrayOf("reason" to "TRANSFER_OVERDUE", none, receipt),
            arrayOf("reason" to "BALANCE_DIFFERS", line, import),
            arrayOf("reason" to "GUESS"),
        ).forEach { changes ->
            assertRefused("chk_reconciliation_exception_subject", CHECK) {
                exception(at, *changes)
            }
        }
    }

    @Test
    fun `one exception is open about one thing, and one journal explains one line`() {
        val at = bank()
        val missing = arrayOf("reason" to "NOT_ON_STATEMENT", "statement_line_id" to null)
        val balance = arrayOf("reason" to "BALANCE_DIFFERS", "statement_line_id" to null)
        val explained =
            settled("JOURNAL_POSTED", at.maker) + ("resolution_journal_id" to at.journal)
        listOf(
            "open_line" to arrayOf<Pair<String, Any?>>(),
            "open_subject" to arrayOf(*missing, "receipt_id" to at.receipt),
            "open_balance" to arrayOf(*balance, "statement_import_id" to at.import),
            "journal" to explained,
        ).forEach { (suffix, row) ->
            exception(at, *row)
            assertRefused("uq_reconciliation_exception_$suffix", UNIQUE) { exception(at, *row) }
        }
    }

    @Test
    fun `an exception is settled whole, in somebody's name with a note or in nobody's`() {
        val at = bank()
        val matched = settled("MATCHED", at.maker)
        exception(at, *settled("MATCHED", null))
        exception(at, *matched, "independence_waived" to true)
        listOf(
            "status" to arrayOf<Pair<String, Any?>>("status" to "DONE"),
            "dates" to arrayOf("resolve_by" to TODAY.minusDays(1)),
            "dates" to arrayOf("resolve_by" to TODAY.plusDays(2), "escalate_on" to TODAY),
            "escalated" to arrayOf("escalated_on" to TODAY),
            "escalated" to arrayOf("escalate_on" to TODAY, "escalated_on" to TODAY),
            "resolved" to arrayOf("status" to "RESOLVED"),
            "resolved" to matched + ("resolved_at" to null),
            "resolved" to matched + ("resolution_note" to null),
            "resolved" to matched + ("resolved_by" to null),
            "resolution" to matched + ("resolution" to "FORGOTTEN"),
            "journal" to matched + ("resolution_journal_id" to at.journal),
            "journal" to settled("JOURNAL_POSTED", at.maker),
            "note" to matched + ("resolution_note" to " "),
            "waived" to settled("MATCHED", null) + ("independence_waived" to true),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_reconciliation_exception_$suffix", CHECK) {
                exception(at, *changes)
            }
        }
    }

    @Test
    fun `what an exception names is its own tenant's`() {
        val at = bank()
        val foreign = bank()
        val none = "statement_line_id" to null
        listOf(
            "account" to arrayOf<Pair<String, Any?>>("settlement_account_id" to foreign.account),
            "line" to arrayOf("statement_line_id" to foreign.line),
            "receipt" to
                arrayOf("reason" to "NOT_ON_STATEMENT", none, "receipt_id" to foreign.receipt),
            "import" to
                arrayOf(
                    "reason" to "BALANCE_DIFFERS",
                    none,
                    "statement_import_id" to foreign.import,
                ),
            "journal" to
                settled("JOURNAL_POSTED", at.maker) +
                ("resolution_journal_id" to foreign.journal),
        ).forEach { (suffix, changes) ->
            assertRefused("fk_reconciliation_exception_$suffix", FOREIGN_KEY) {
                exception(at, *changes)
            }
        }
    }

    @Test
    fun `a record is shown once each way, and only an approved account has a first day`() {
        val at = bank()
        val shown =
            arrayOf(
                "match_status" to "MATCHED",
                "receipt_id" to at.receipt,
                "matched_at" to now,
            )
        line(at, 2, *shown)
        line(at, 3, *shown, "direction" to "OUT")
        assertRefused("uq_statement_line_receipt", UNIQUE) { line(at, 4, *shown) }
        assertRefused("chk_statement_line_match", CHECK) {
            line(at, 4, "match_status" to "MATCHED", "matched_at" to now)
        }
        assertRefused("chk_settlement_account_reconciled_from", CHECK) {
            settlementAccount(fixture.payments.tenant(), "reconciled_from" to TODAY)
        }
    }

    @Test
    fun `the application role rewrites nothing an exception is about and deletes nothing`() {
        exception(bank())
        listOf(
            "UPDATE public.reconciliation_exception SET reason = reason",
            "UPDATE public.reconciliation_exception SET statement_line_id = statement_line_id",
            "UPDATE public.reconciliation_exception SET receipt_id = receipt_id",
            "UPDATE public.reconciliation_exception SET opened_on = opened_on",
            "UPDATE public.reconciliation_exception SET resolve_by = resolve_by",
            "DELETE FROM public.reconciliation_exception",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun bank(): Bank {
        val tenant = fixture.society().tenant
        val profile =
            insert(
                "file_profile",
                tenant.id,
                mapOf(
                    "code" to "BANK",
                    "name" to "Bank",
                    "kind" to "STATEMENT",
                    "format" to "CAMT_053",
                    "definition" to JSONB.jsonb("{}"),
                    "status" to "ACTIVE",
                ),
            )
        val account =
            settlementAccount(
                tenant,
                "status" to "APPROVED",
                "decided_by" to tenant.checker,
                "decided_at" to now,
                "reconciled_from" to TODAY,
            )
        val statement =
            StatementResourceSeeder(dsl).seed(tenant.id, account, profile, "FT1")
        val journal = journal(tenant)
        return Bank(
            id = tenant.id,
            maker = tenant.maker,
            account = account,
            import = statement.getValue(ResourceKind.STATEMENT_IMPORT),
            line = statement.getValue(ResourceKind.STATEMENT_LINE),
            receipt = receipt(tenant, journal),
            journal = journal,
        )
    }

    private fun settlementAccount(
        tenant: Tenant,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "settlement_account",
            tenant.id,
            mapOf<String, Any?>(
                "code" to "MAIN",
                "name" to "Main account",
                "kind" to "BANK",
                "branch_id" to tenant.branch,
                "currency_code" to "KES",
                "mapping_set_id" to tenant.mappingSet,
                "gl_account_id" to tenant.glAccount,
                "statement_expected" to false,
                "status" to "PENDING",
                "proposed_by" to tenant.maker,
                "proposed_at" to now,
            ) + changes,
        )

    /** A receipt of the tenant's own acts, so that it needs no account. */
    private fun receipt(
        tenant: Tenant,
        journal: UUID,
    ): UUID =
        insert(
            "receipt",
            tenant.id,
            mapOf(
                "receipt_number" to "R00000001",
                "channel" to "INTERNAL",
                "branch_id" to tenant.branch,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "business_date" to TODAY,
                "value_date" to TODAY,
                "external_reference" to "FT1",
                "source" to "CAPTURED",
                "status" to "IN_SUSPENSE",
                "settlement_journal_id" to journal,
            ),
        )

    private fun journal(tenant: Tenant): UUID =
        ledger.insertBalancedJournal(
            JournalSchemaFixture.Tenant(
                organisationId = tenant.id,
                branchId = tenant.branch,
                fiscalPeriodId =
                    dsl
                        .selectFrom(ACCOUNTING_FISCAL_PERIOD)
                        .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(tenant.id))
                        .fetchSingle()
                        .id!!,
                debitAccountId = tenant.glAccount,
                creditAccountId = ledger.insertAccount(tenant.id, "2010", "LIABILITY"),
            ),
        )

    /** Settled so, by [by], with a note exactly when somebody did it. */
    private fun settled(
        resolution: String,
        by: UUID?,
    ): Array<Pair<String, Any?>> =
        arrayOf(
            "status" to "RESOLVED",
            "resolution" to resolution,
            "resolved_at" to now,
            "resolved_by" to by,
            "resolution_note" to by?.let { "The bank confirmed it" },
        )

    private fun exception(
        at: Bank,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "reconciliation_exception",
            at.id,
            mapOf<String, Any?>(
                "reason" to "UNEXPLAINED_IN",
                "settlement_account_id" to at.account,
                "statement_line_id" to at.line,
                "status" to "OPEN",
                "opened_on" to TODAY,
            ) + changes,
        )

    private fun line(
        at: Bank,
        number: Int,
        vararg changes: Pair<String, Any?>,
    ) = insert(
        "statement_line",
        at.id,
        mapOf<String, Any?>(
            "settlement_account_id" to at.account,
            "statement_import_id" to at.import,
            "line_number" to number,
            "booked_on" to TODAY,
            "value_date" to TODAY,
            "direction" to "IN",
            "amount" to BigDecimal.TEN,
            "reference" to "L$number",
            "occurrence" to 1,
        ) + changes,
        stamps = mapOf("created_at" to now),
    )

    private fun insert(
        table: String,
        tenant: UUID,
        row: Map<String, Any?>,
        stamps: Map<String, Any?> = mapOf("created_at" to now, "updated_at" to now),
    ): UUID {
        val id = uuidV7()
        val values = row + stamps + mapOf("id" to id, "organisation_id" to tenant)
        dsl
            .insertInto(DSL.table(DSL.name(table)))
            .columns(values.keys.map { DSL.field(DSL.name(it)) })
            .values(values.values.map { DSL.value(it) })
            .execute()
        return id
    }

    private fun assertRefused(
        constraint: String,
        sqlState: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (ex: DataAccessException) {
            val cause = ex.mostSpecificCause as PSQLException
            assertEquals(constraint, cause.serverErrorMessage?.constraint, cause.message)
            assertEquals(sqlState, cause.sqlState, cause.message)
            return
        }
        fail("expected $constraint")
    }

    private companion object {
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
        val TODAY: LocalDate = LocalDate.of(2027, 1, 4)
    }
}
