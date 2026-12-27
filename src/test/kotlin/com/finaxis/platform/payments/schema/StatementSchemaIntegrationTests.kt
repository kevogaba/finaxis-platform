package com.finaxis.platform.payments.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.payments.PaymentFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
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
 * The tables `V115` creates (#571; ERD "Statements"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class StatementSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = PaymentFixture(context, dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with one profile and one settlement account. */
    private data class Bank(
        val tenant: Tenant,
        val profile: UUID,
        val account: UUID,
    )

    @Test
    fun `a file is taken once for an account unless it was refused`() {
        val bank = bank()
        import(bank, *REFUSED)
        import(bank)
        assertRefused("uq_statement_import_digest", UNIQUE) { import(bank) }
        import(bank, *REFUSED)
        import(bank, "content_digest" to ByteArray(32) { 1 })
    }

    @Test
    fun `an import says what its status promises and no more`() {
        val bank = bank()
        listOf(
            "digest" to listOf("content_digest" to ByteArray(31)),
            "period" to listOf("period_from" to DAY.plusDays(1)),
            "status" to listOf("status" to "DONE"),
            "counts" to listOf("status" to "PARSED"),
            "counts" to listOf("line_count" to 1),
            "counts" to listOf("closing_balance" to BigDecimal.ONE),
            "counts" to listOf("status" to "PARSED", "line_count" to 1, "new_line_count" to 2),
            "findings" to listOf("status" to "REFUSED"),
            "findings" to listOf("status" to "REFUSED", "findings" to JSONB.jsonb("[]")),
            "findings" to listOf("status" to "REFUSED", "findings" to JSONB.jsonb("{}")),
            "findings" to listOf("findings" to JSONB.jsonb("[1]")),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_statement_import_$suffix", CHECK) {
                import(bank, *changes.toTypedArray())
            }
        }
    }

    @Test
    fun `a transaction is kept once for an account, one without a reference too`() {
        val bank = bank()
        val first = import(bank)
        val second = import(bank, "content_digest" to ByteArray(32) { 1 })
        line(bank, first)
        line(bank, first, "line_number" to 2, "reference" to null)
        line(bank, first, "line_number" to 3, "occurrence" to 2)
        assertRefused("uq_statement_line_identity", UNIQUE) { line(bank, second) }
        assertRefused("uq_statement_line_identity", UNIQUE) {
            line(bank, second, "reference" to null)
        }
        assertRefused("uq_statement_line_number", UNIQUE) {
            line(bank, first, "reference" to "OTHER")
        }
    }

    @Test
    fun `the columns of a line are bounded and a match names one thing`() {
        val bank = bank()
        val import = import(bank)
        val matched = arrayOf("match_status" to "MATCHED", "matched_at" to now)
        listOf(
            "number" to listOf("line_number" to 0),
            "direction" to listOf("direction" to "CREDIT"),
            "amount" to listOf("amount" to BigDecimal.ZERO),
            "reference" to listOf("reference" to " "),
            "reference" to listOf("reference" to "x".repeat(101)),
            "occurrence" to listOf("occurrence" to 0),
            "details_enc" to listOf("details_enc" to ""),
            "payer_index" to listOf("payer_index" to ByteArray(31)),
            "match_status" to listOf("match_status" to "DONE", "matched_at" to now),
            "match" to matched.toList(),
            "match" to listOf("match_status" to "IGNORED"),
            "match" to listOf("matched_at" to now),
            "match" to listOf("receipt_id" to uuidV7()),
            "match" to
                listOf(*matched, "receipt_id" to uuidV7(), "payout_instruction_id" to uuidV7()),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_statement_line_$suffix", CHECK) {
                line(bank, import, *changes.toTypedArray())
            }
        }
    }

    @Test
    fun `what a statement names is its own tenant's and account's`() {
        val bank = bank()
        val foreign = bank()
        assertRefused("fk_statement_import_account", FOREIGN_KEY) {
            import(bank, "settlement_account_id" to foreign.account)
        }
        assertRefused("fk_statement_import_profile", FOREIGN_KEY) {
            import(bank, "file_profile_id" to foreign.profile)
        }
        assertRefused("fk_statement_import_stored_object", FOREIGN_KEY) {
            import(bank, "stored_object_id" to file(foreign.tenant))
        }
        val other = bank.copy(account = account(bank.tenant, bank.profile, "SECOND", "1011"))
        val import = import(bank)
        assertRefused("fk_statement_line_import", FOREIGN_KEY) { line(other, import) }
    }

    @Test
    fun `the application role rewrites no transaction and deletes nothing`() {
        val bank = bank()
        val import = import(bank)
        line(bank, import)
        listOf(
            "UPDATE public.statement_import SET content_digest = content_digest",
            "UPDATE public.statement_line SET amount = amount + 1",
            "UPDATE public.statement_line SET reference = 'X'",
            "DELETE FROM public.statement_line",
            "DELETE FROM public.statement_import",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun bank(): Bank {
        val tenant = fixture.tenant()
        val profile =
            insert(
                "file_profile",
                tenant,
                mapOf(
                    "code" to "BANK",
                    "name" to "Bank",
                    "kind" to "STATEMENT",
                    "format" to "MT940",
                    "definition" to JSONB.jsonb("{}"),
                    "status" to "ACTIVE",
                ),
            )
        return Bank(tenant, profile, account(tenant, profile, "MAIN", null))
    }

    /** An account on the tenant's own GL account, or on a new one with the code [ledger]. */
    private fun account(
        tenant: Tenant,
        profile: UUID,
        code: String,
        ledger: String?,
    ): UUID =
        insert(
            "settlement_account",
            tenant,
            mapOf(
                "code" to code,
                "name" to code,
                "kind" to "BANK",
                "branch_id" to tenant.branch,
                "currency_code" to "KES",
                "mapping_set_id" to tenant.mappingSet,
                "gl_account_id" to
                    (ledger?.let { fixture.settlementAccount(tenant, it) } ?: tenant.glAccount),
                "statement_profile_id" to profile,
                "statement_expected" to false,
                "status" to "PENDING",
                "proposed_by" to tenant.maker,
                "proposed_at" to now,
            ),
        )

    private fun import(
        bank: Bank,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "statement_import",
            bank.tenant,
            mapOf<String, Any?>(
                "settlement_account_id" to bank.account,
                "file_profile_id" to bank.profile,
                "stored_object_id" to file(bank.tenant),
                "content_digest" to ByteArray(32),
                "period_from" to DAY,
                "period_to" to DAY,
                "status" to "UPLOADED",
            ) + changes,
        )

    private fun line(
        bank: Bank,
        import: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "statement_line",
            bank.tenant,
            mapOf<String, Any?>(
                "settlement_account_id" to bank.account,
                "statement_import_id" to import,
                "line_number" to 1,
                "booked_on" to DAY,
                "value_date" to DAY,
                "direction" to "IN",
                "amount" to BigDecimal.TEN,
                "reference" to "R1",
                "occurrence" to 1,
                "match_status" to "UNMATCHED",
            ) + changes,
            stamps = mapOf("created_at" to now),
        )

    private fun file(tenant: Tenant): UUID =
        insert(
            "stored_object",
            tenant,
            mapOf(
                "storage_key" to uuidV7().toString(),
                "content_type" to "application/octet-stream",
                "size_bytes" to 1L,
                "sha256" to ByteArray(32),
                "object_key_enc" to "not-read",
                "encryption_format" to "AES-256-GCM.v1",
                "status" to "STORED",
            ),
        )

    private fun insert(
        table: String,
        tenant: Tenant,
        row: Map<String, Any?>,
        stamps: Map<String, Any?> = mapOf("created_at" to now, "updated_at" to now),
    ): UUID {
        val id = uuidV7()
        val values = row + stamps + mapOf("id" to id, "organisation_id" to tenant.id)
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
        val DAY: LocalDate = LocalDate.of(2026, 12, 1)
        val REFUSED =
            arrayOf<Pair<String, Any?>>(
                "status" to "REFUSED",
                "findings" to JSONB.jsonb("[{}]"),
            )
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
    }
}
