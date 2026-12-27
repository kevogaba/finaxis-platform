package com.finaxis.platform.payments.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.payments.CheckoffFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.TillFixture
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
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The tables `V123` creates (#581; ERD "Check-off"): each refusal by the constraint's name and
 * SQLSTATE, and the application role's privileges. A row is the valid one of its helper with the
 * columns a case changes, written through the application's connection, the role production runs
 * as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class CheckoffRemittanceSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val staff = CheckoffFixture(context, dsl)
    private val ledger = JournalSchemaFixture(dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with an employer's month, a layout, a member and a posted journal. */
    private data class Setting(
        val tenant: Tenant,
        val employer: UUID,
        val cycle: UUID,
        val profile: UUID,
        val member: UUID,
        val journal: UUID,
    )

    @Test
    fun `a month has one file at work, and a file and a payment count once`() {
        val at = setting()
        val digest = ByteArray(32) { 1 }
        val payment = receipt(at, "FT1")
        val file = file(at.tenant)
        val credited = paid(payment) + mapOf("status" to "CREDITED", "credited_at" to now)
        remittance(
            at,
            credited + mapOf("content_digest" to digest, "stored_object_id" to file),
        )
        assertRefused("uq_checkoff_remittance_content", UNIQUE) {
            remittance(at, mapOf("content_digest" to digest))
        }
        assertRefused("uq_checkoff_remittance_receipt", UNIQUE) { remittance(at, credited) }
        assertRefused("uq_checkoff_remittance_stored_object", UNIQUE) {
            remittance(at, mapOf("stored_object_id" to file))
        }
        val dropped = mapOf("status" to "WITHDRAWN", "decided_by" to at.tenant.maker)
        remittance(at, dropped + mapOf("decided_at" to now, "content_digest" to digest))
        remittance(at)
        assertRefused("uq_checkoff_remittance_undecided", UNIQUE) { remittance(at) }
    }

    @Test
    fun `a remittance says what its status promises and no more`() {
        val at = setting()
        val paid = paid(receipt(at, "FT1"))
        val short = paid + mapOf("unpaid_count" to 1, "unpaid_amount" to BigDecimal.ONE)
        val asked = short + mapOf("proposed_by" to at.tenant.maker, "proposed_at" to now)
        val pending = asked + mapOf("status" to "PENDING")
        val answered = asked + mapOf("decided_by" to at.tenant.checker, "decided_at" to now)
        val own = answered + mapOf("decided_by" to at.tenant.maker)
        val rejected = answered + mapOf("status" to "REJECTED", "decision_reason" to "Not them")
        val unread = mapOf("line_count" to null, "file_amount" to null)
        val refused = unread + mapOf("status" to "REFUSED")
        listOf(
            "content" to mapOf("line_count" to null),
            "content" to mapOf("status" to "UPLOADED"),
            "content" to mapOf("file_amount" to BigDecimal.ZERO),
            "credited" to mapOf("credited_at" to now),
            "credited" to paid + mapOf("status" to "CREDITED"),
            "decision" to mapOf("decided_by" to at.tenant.checker, "decided_at" to now),
            "decision" to answered + mapOf("status" to "PENDING"),
            "decision" to asked + mapOf("status" to "APPROVED"),
            "decision_reason" to mapOf("decision_reason" to "Because"),
            "decision_reason" to rejected + mapOf("decision_reason" to null),
            "decision_reason" to rejected + mapOf("decision_reason" to " "),
            "digest" to mapOf("content_digest" to ByteArray(31)),
            "findings" to mapOf("findings" to JSONB.jsonb("[{}]")),
            "findings" to refused,
            "findings" to refused + mapOf("findings" to JSONB.jsonb("[]")),
            "payment" to mapOf("status" to "APPROVED"),
            "payment" to pending + mapOf("unpaid_amount" to BigDecimal.TEN),
            "payment" to pending + mapOf("unpaid_count" to 0),
            "proposal" to short + mapOf("status" to "PENDING"),
            "proposal" to mapOf("proposed_by" to at.tenant.maker, "proposed_at" to now),
            "row_version" to mapOf("row_version" to -1L),
            "second_actor" to rejected + mapOf("decided_by" to at.tenant.maker),
            "self_approved" to own + mapOf("status" to "APPROVED"),
            "self_approved" to answered + mapOf("status" to "APPROVED", "self_approved" to true),
            "status" to paid + mapOf("status" to "DONE"),
            "withdrawn" to answered + mapOf("status" to "WITHDRAWN"),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_checkoff_remittance_$suffix", CHECK) { remittance(at, changes) }
        }
        remittance(at, own + mapOf("status" to "WITHDRAWN"))
        remittance(at, rejected)
        remittance(at, refused + mapOf("findings" to JSONB.jsonb("[{}]")))
        remittance(at, own + mapOf("status" to "APPROVED", "self_approved" to true))
    }

    @Test
    fun `a line is a person of the file, or one the file leaves out`() {
        val at = setting()
        val remittance = remittance(at)
        val nobody = arrayOf("member_id" to null, "expected_amount" to BigDecimal.ZERO)
        val unknown = arrayOf(*nobody, "variance_kind" to "UNKNOWN", "line_number" to 2)
        val receipt = receipt(at, "FT1")
        line(at, remittance, "receipt_id" to receipt)
        line(at, remittance, *unknown, "payroll_number_enc" to "sealed")
        assertRefused("uq_checkoff_remittance_line_number", UNIQUE) {
            line(at, remittance, *unknown)
        }
        assertRefused("uq_checkoff_remittance_line_member", UNIQUE) {
            line(at, remittance, "line_number" to 3)
        }
        assertRefused("uq_checkoff_remittance_line_receipt", UNIQUE) {
            line(at, remittance, *unknown, "line_number" to 3, "receipt_id" to receipt)
        }
        listOf(
            "amounts" to listOf("unpaid_amount" to BigDecimal(11)),
            "amounts" to listOf("expected_amount" to BigDecimal(-1)),
            "number" to listOf("line_number" to 0),
            "payroll_number_enc" to listOf("payroll_number_enc" to "sealed"),
            "person" to listOf("variance_kind" to "UNKNOWN"),
            "person" to listOf(*nobody),
            "person" to listOf(*unknown, "expected_amount" to BigDecimal.ONE),
            "person" to listOf("line_number" to null),
            "receipt" to listOf("receipt_id" to receipt, "unpaid_amount" to BigDecimal.TEN),
            "variance_kind" to listOf("variance_kind" to "OTHER"),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_checkoff_remittance_line_$suffix", CHECK) {
                line(at, remittance, *changes.toTypedArray())
            }
        }
        val credited = mapOf("status" to "CREDITED", "credited_at" to now)
        val other = remittance(at, paid(receipt) + credited)
        line(
            at,
            other,
            "line_number" to null,
            "amount" to BigDecimal.ZERO,
            "variance_kind" to "STOPPED",
        )
    }

    @Test
    fun `what a remittance and its lines name is their own tenant's`() {
        val at = setting()
        val foreign = setting()
        val remittance = remittance(at)
        val credited = mapOf("status" to "CREDITED", "credited_at" to now)
        assertRefused("fk_checkoff_remittance_cycle", FOREIGN_KEY) {
            remittance(at, mapOf("checkoff_cycle_id" to foreign.cycle))
        }
        assertRefused("fk_checkoff_remittance_profile", FOREIGN_KEY) {
            remittance(
                at,
                paid(receipt(at, "FT1")) + credited + mapOf("file_profile_id" to foreign.profile),
            )
        }
        assertRefused("fk_checkoff_remittance_stored_object", FOREIGN_KEY) {
            val file = file(foreign.tenant)
            remittance(
                at,
                paid(receipt(at, "FT2")) + credited + mapOf("stored_object_id" to file),
            )
        }
        assertRefused("fk_checkoff_remittance_receipt", FOREIGN_KEY) {
            remittance(at, paid(receipt(foreign, "FT1")) + credited)
        }
        assertRefused("fk_checkoff_remittance_line_remittance", FOREIGN_KEY) {
            line(foreign, remittance)
        }
        assertRefused("fk_checkoff_remittance_line_member", FOREIGN_KEY) {
            line(at, remittance, "member_id" to foreign.member)
        }
        assertRefused("fk_checkoff_remittance_line_receipt", FOREIGN_KEY) {
            line(at, remittance, "receipt_id" to receipt(foreign, "FT2"))
        }
    }

    @Test
    fun `the application role rewrites nothing the file says and deletes nothing`() {
        val at = setting()
        line(at, remittance(at))
        listOf(
            "UPDATE public.checkoff_remittance SET checkoff_cycle_id = checkoff_cycle_id",
            "UPDATE public.checkoff_remittance SET content_digest = content_digest",
            "UPDATE public.checkoff_remittance_line SET amount = amount + 1",
            "UPDATE public.checkoff_remittance_line SET member_id = member_id",
            "DELETE FROM public.checkoff_remittance_line",
            "DELETE FROM public.checkoff_remittance",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun setting(): Setting {
        val tenant = fixture.society().tenant
        val employer = staff.employer(tenant, "EMP")
        val cycle =
            insert(
                "checkoff_cycle",
                tenant,
                mapOf(
                    "employer_id" to employer,
                    "period" to MONTH,
                    "currency_code" to "KES",
                    "status" to "OPEN",
                ),
            )
        val profile =
            insert(
                "file_profile",
                tenant,
                mapOf(
                    "code" to "REMITTANCE",
                    "name" to "Remittance",
                    "kind" to "CHECKOFF_REMITTANCE",
                    "format" to "CSV",
                    "definition" to JSONB.jsonb("""{"columns":[]}"""),
                    "status" to "ACTIVE",
                ),
            )
        val member =
            MemberSchemaFixture(dsl)
                .member(tenant.id, tenant.branch, MemberSchemaFixture.Row(number = "M-1"))
        return Setting(tenant, employer, cycle, profile, member, journal(tenant))
    }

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

    /** The payment of an employer, under [reference]. */
    private fun receipt(
        at: Setting,
        reference: String,
    ): UUID =
        insert(
            "receipt",
            at.tenant,
            mapOf(
                "receipt_number" to "R0000000" + reference.last(),
                "channel" to "INTERNAL",
                "branch_id" to at.tenant.branch,
                "employer_id" to at.employer,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "business_date" to MONTH,
                "value_date" to MONTH,
                "external_reference" to reference,
                "source" to "CAPTURED",
                "status" to "SPLIT",
                "settlement_journal_id" to at.journal,
            ),
        )

    /** What a payment that covers the whole file adds to a remittance. */
    private fun paid(receipt: UUID): Map<String, Any?> =
        mapOf(
            "receipt_id" to receipt,
            "unpaid_count" to 0,
            "unpaid_amount" to BigDecimal.ZERO,
        )

    private fun remittance(
        at: Setting,
        changes: Map<String, Any?> = emptyMap(),
    ): UUID =
        insert(
            "checkoff_remittance",
            at.tenant,
            mapOf<String, Any?>(
                "checkoff_cycle_id" to at.cycle,
                "file_profile_id" to at.profile,
                "stored_object_id" to file(at.tenant),
                "content_digest" to Random.nextBytes(32),
                "status" to "READ",
                "line_count" to 1,
                "file_amount" to BigDecimal.TEN,
            ) + changes,
        )

    private fun line(
        at: Setting,
        remittance: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "checkoff_remittance_line",
            at.tenant,
            mapOf<String, Any?>(
                "checkoff_remittance_id" to remittance,
                "line_number" to 1,
                "member_id" to at.member,
                "amount" to BigDecimal.TEN,
                "expected_amount" to BigDecimal.TEN,
                "variance_kind" to "NONE",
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
        val MONTH: LocalDate = LocalDate.of(2027, 1, 1)
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
    }
}
