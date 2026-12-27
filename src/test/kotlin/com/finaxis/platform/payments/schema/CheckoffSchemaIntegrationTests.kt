package com.finaxis.platform.payments.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.payments.CheckoffFixture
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
 * The tables `V118` creates (#575; ERD "Check-off"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class CheckoffSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = PaymentFixture(context, dsl)
    private val staff = CheckoffFixture(context, dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with an employer, a member and a schedule layout. */
    private data class Setting(
        val tenant: Tenant,
        val employer: UUID,
        val member: UUID,
        val profile: UUID,
    )

    @Test
    fun `an employer has one cycle for each month, and a month starts on its first day`() {
        val at = setting()
        cycle(at)
        assertRefused("uq_checkoff_cycle_period", UNIQUE) { cycle(at) }
        cycle(at, "period" to MONTH.plusMonths(1))
        assertRefused("chk_checkoff_cycle_period", CHECK) {
            cycle(at, "period" to MONTH.plusDays(1))
        }
    }

    @Test
    fun `a cycle says what its status promises and no more`() {
        val at = setting()
        val requested = requested(at)
        val scheduled = scheduled(at)
        listOf(
            "currency" to mapOf("currency_code" to "kes"),
            "status" to scheduled + mapOf("status" to "DONE"),
            "request" to mapOf("status" to "BUILDING"),
            "request" to mapOf("schedule_profile_id" to at.profile),
            "request" to requested + mapOf("schedule_as_of" to null),
            "failure" to requested + mapOf("schedule_failure_code" to "OTHER"),
            "failure" to
                requested +
                mapOf("status" to "BUILDING", "schedule_failure_code" to "NOTHING_EXPECTED"),
            "schedule" to requested + mapOf("status" to "SCHEDULED"),
            "schedule" to requested + mapOf("line_count" to 1),
            "schedule" to scheduled + mapOf("schedule_object_id" to null),
            "schedule" to scheduled + mapOf("status" to "BUILDING"),
            "counts" to scheduled + mapOf("line_count" to 0),
            "counts" to scheduled + mapOf("excluded_count" to -1),
            "counts" to scheduled + mapOf("expected_amount" to BigDecimal.ZERO),
            "counts" to scheduled + mapOf("schedule_digest" to ByteArray(31)),
            "closed" to mapOf("status" to "CLOSED"),
            "closed" to mapOf("closed_at" to now),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_checkoff_cycle_$suffix", CHECK) {
                cycle(at, *changes.toList().toTypedArray())
            }
        }
        cycle(at, *requested.toList().toTypedArray(), "schedule_failure_code" to "NOT_ENCODABLE")
        cycle(at, *scheduled.toList().toTypedArray(), "period" to MONTH.plusMonths(1))
    }

    @Test
    fun `a line asks for money or says why not, once for each obligation and schedule`() {
        val at = setting()
        val cycle = cycle(at)
        line(at, cycle)
        assertRefused("uq_checkoff_schedule_line_obligation", UNIQUE) { line(at, cycle) }
        line(at, cycle, "schedule_run" to 2)
        line(at, cycle, *EXCLUDED, "schedule_run" to 3)
        assertRefused("uq_checkoff_schedule_line_obligation", UNIQUE) {
            line(at, cycle, *EXCLUDED, "schedule_run" to 3)
        }
        listOf(
            "run" to listOf("schedule_run" to 0),
            "type" to listOf("obligation_type" to "TAX"),
            "reference" to listOf("obligation_reference" to ""),
            "excluded" to listOf(*EXCLUDED, "excluded_reason" to "OTHER"),
            "content" to listOf("obligation_reference" to null),
            "content" to listOf("expected_amount" to BigDecimal.ZERO),
            "content" to listOf("overdue_amount" to BigDecimal(11)),
            "content" to listOf("excluded_reason" to "NOT_ACTIVE"),
            "content" to listOf(*EXCLUDED, "expected_amount" to BigDecimal.ONE),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_checkoff_schedule_line_$suffix", CHECK) {
                line(at, cycle, "schedule_run" to 4, *changes.toTypedArray())
            }
        }
    }

    @Test
    fun `what a cycle and its lines name is their own tenant's`() {
        val at = setting()
        val foreign = setting()
        assertRefused("fk_checkoff_cycle_employer", FOREIGN_KEY) {
            cycle(at, "employer_id" to foreign.employer)
        }
        assertRefused("fk_checkoff_cycle_profile", FOREIGN_KEY) {
            val changes = requested(at) + mapOf("schedule_profile_id" to foreign.profile)
            cycle(at, *changes.toList().toTypedArray())
        }
        assertRefused("fk_checkoff_cycle_schedule_object", FOREIGN_KEY) {
            val changes = scheduled(at) + mapOf("schedule_object_id" to file(foreign.tenant))
            cycle(at, *changes.toList().toTypedArray())
        }
        val cycle = cycle(at)
        assertRefused("fk_checkoff_schedule_line_member", FOREIGN_KEY) {
            line(at, cycle, "member_id" to foreign.member)
        }
        assertRefused("fk_checkoff_schedule_line_cycle", FOREIGN_KEY) { line(foreign, cycle) }
    }

    @Test
    fun `the application role rewrites no line, moves no cycle and deletes nothing`() {
        val at = setting()
        line(at, cycle(at))
        listOf(
            "UPDATE public.checkoff_cycle SET employer_id = employer_id",
            "UPDATE public.checkoff_cycle SET period = period",
            "UPDATE public.checkoff_schedule_line SET expected_amount = expected_amount + 1",
            "DELETE FROM public.checkoff_schedule_line",
            "DELETE FROM public.checkoff_cycle",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun setting(): Setting {
        val tenant = fixture.tenant()
        val profile =
            insert(
                "file_profile",
                tenant,
                mapOf(
                    "code" to "SCHEDULE",
                    "name" to "Schedule",
                    "kind" to "CHECKOFF_SCHEDULE",
                    "format" to "CSV",
                    "definition" to JSONB.jsonb("""{"columns":[]}"""),
                    "status" to "ACTIVE",
                ),
            )
        val member =
            MemberSchemaFixture(dsl)
                .member(tenant.id, tenant.branch, MemberSchemaFixture.Row(number = "M-1"))
        return Setting(tenant, staff.employer(tenant, "EMP"), member, profile)
    }

    /** What an asked-for schedule adds to a cycle. */
    private fun requested(at: Setting): Map<String, Any?> =
        mapOf(
            "schedule_run" to 1,
            "schedule_profile_id" to at.profile,
            "schedule_as_of" to MONTH,
            "schedule_requested_by" to at.tenant.maker,
        )

    /** What a schedule that was built adds to a cycle. */
    private fun scheduled(at: Setting): Map<String, Any?> =
        requested(at) +
            mapOf(
                "status" to "SCHEDULED",
                "schedule_object_id" to file(at.tenant),
                "schedule_digest" to ByteArray(32),
                "line_count" to 1,
                "excluded_count" to 0,
                "expected_amount" to BigDecimal.TEN,
                "scheduled_at" to now,
            )

    private fun cycle(
        at: Setting,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "checkoff_cycle",
            at.tenant,
            mapOf<String, Any?>(
                "employer_id" to at.employer,
                "period" to MONTH,
                "currency_code" to "KES",
                "status" to "OPEN",
            ) + changes,
        )

    private fun line(
        at: Setting,
        cycle: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "checkoff_schedule_line",
            at.tenant,
            mapOf<String, Any?>(
                "checkoff_cycle_id" to cycle,
                "schedule_run" to 1,
                "member_id" to at.member,
                "obligation_type" to "LOAN",
                "obligation_reference" to "L-1",
                "expected_amount" to BigDecimal.TEN,
                "overdue_amount" to BigDecimal.ZERO,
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
        val EXCLUDED =
            arrayOf<Pair<String, Any?>>(
                "obligation_type" to null,
                "obligation_reference" to null,
                "expected_amount" to BigDecimal.ZERO,
                "excluded_reason" to "NOT_ACTIVE",
            )
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
    }
}
