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
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The tables `V124` creates (#582; ERD "End of day"): each refusal by the constraint's name and
 * SQLSTATE, and the application role's privileges. A row is the valid one of its helper with the
 * columns a case changes, written through the application's connection, the role production runs
 * as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DayEndSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = PaymentFixture(context, dsl)
    private val now = OffsetDateTime.now()

    @Test
    fun `one request waits for a day, and any number is decided`() {
        val tenant = fixture.tenant()
        override(tenant)
        assertRefused("uq_business_date_override_pending", UNIQUE) { override(tenant) }
        override(tenant, "business_date" to DAY.plusDays(1))
        repeat(2) { override(tenant, *approved(tenant)) }
    }

    @Test
    fun `an override says what its status promises and no more`() {
        val tenant = fixture.tenant()
        val approved = approved(tenant)
        val own = arrayOf(*approved, "decided_by" to tenant.maker)
        val rejected = arrayOf(*approved, "status" to "REJECTED", "decision_reason" to "No")
        listOf(
            "decision" to arrayOf("decided_by" to tenant.checker, "decided_at" to now),
            "decision" to arrayOf("status" to "APPROVED"),
            "decision_reason" to arrayOf("decision_reason" to "Because"),
            "decision_reason" to arrayOf(*rejected, "decision_reason" to null),
            "decision_reason" to arrayOf(*rejected, "decision_reason" to " "),
            "failed_checks" to arrayOf("failed_checks" to JSONB.jsonb("[]")),
            "failed_checks" to arrayOf("failed_checks" to JSONB.jsonb("{}")),
            "request_reason" to arrayOf("request_reason" to " "),
            "row_version" to arrayOf("row_version" to -1L),
            "second_actor" to arrayOf(*rejected, "decided_by" to tenant.maker),
            "self_approved" to own,
            "self_approved" to arrayOf(*approved, "self_approved" to true),
            "status" to arrayOf(*approved, "status" to "DONE"),
            "used" to arrayOf(*approved, "status" to "USED"),
            "used" to arrayOf(*approved, "used_at" to now),
            "withdrawn" to arrayOf(*approved, "status" to "WITHDRAWN"),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_business_date_override_$suffix", CHECK) {
                override(tenant, *changes)
            }
        }
        override(tenant, *rejected)
        override(tenant, *own, "status" to "WITHDRAWN")
        override(tenant, *own, "self_approved" to true)
        override(tenant, *approved, "status" to "USED", "used_at" to now)
    }

    @Test
    fun `something is carried forward once for each day, and it is one thing`() {
        val tenant = fixture.tenant()
        val account = account(tenant)
        carry(tenant, "settlement_account_id" to account)
        carry(tenant, "settlement_account_id" to account, "business_date" to DAY.plusDays(1))
        assertRefused("uq_day_end_carry_forward_subject", UNIQUE) {
            carry(tenant, "settlement_account_id" to account)
        }
        assertRefused("chk_day_end_carry_forward_subject", CHECK) { carry(tenant) }
        assertRefused("chk_day_end_carry_forward_subject", CHECK) {
            carry(tenant, "settlement_account_id" to account, "suspense_item_id" to uuidV7())
        }
        assertRefused("chk_day_end_carry_forward_reason", CHECK) {
            carry(tenant, "settlement_account_id" to account, "reason" to " ")
        }
    }

    @Test
    fun `what is carried forward and what a day ended under are their own tenant's`() {
        val tenant = fixture.tenant()
        val foreign = fixture.tenant()
        assertRefused("fk_day_end_carry_forward_settlement_account", FOREIGN_KEY) {
            carry(tenant, "settlement_account_id" to account(foreign))
        }
        assertRefused("fk_day_end_carry_forward_suspense_item", FOREIGN_KEY) {
            carry(tenant, "suspense_item_id" to uuidV7())
        }
        assertRefused("fk_day_end_carry_forward_reconciliation_exception", FOREIGN_KEY) {
            carry(tenant, "reconciliation_exception_id" to uuidV7())
        }
        val other = override(foreign)
        assertRefused("fk_business_date_history_override", FOREIGN_KEY) {
            dsl.execute(
                "INSERT INTO public.business_date_history (organisation_id, event_type, " +
                    "to_status, to_business_date, occurred_at, created_at, " +
                    "business_date_override_id) VALUES (?, 'ADVANCED', 'OPEN', ?, NOW(), " +
                    "NOW(), ?)",
                tenant.id,
                DAY.plusDays(1),
                other,
            )
        }
    }

    @Test
    fun `the application role rewrites neither what was asked nor why something stays open`() {
        listOf(
            "UPDATE public.business_date_override SET request_reason = request_reason",
            "UPDATE public.business_date_override SET failed_checks = failed_checks",
            "UPDATE public.business_date_override SET proposed_by = proposed_by",
            "DELETE FROM public.business_date_override",
            "UPDATE public.day_end_carry_forward SET reason = reason",
            "DELETE FROM public.day_end_carry_forward",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun approved(tenant: Tenant): Array<Pair<String, Any?>> =
        arrayOf("status" to "APPROVED", "decided_by" to tenant.checker, "decided_at" to now)

    private fun override(
        tenant: Tenant,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "business_date_override",
            tenant,
            mapOf<String, Any?>(
                "business_date" to DAY,
                "failed_checks" to JSONB.jsonb("""["tills_closed"]"""),
                "request_reason" to "The branch lost power",
                "status" to "PENDING",
                "proposed_by" to tenant.maker,
                "proposed_at" to now,
                "updated_at" to now,
            ) + changes,
        )

    private fun carry(
        tenant: Tenant,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "day_end_carry_forward",
            tenant,
            mapOf<String, Any?>(
                "business_date" to DAY,
                "reason" to "The bank's site is down",
                "created_by" to tenant.maker,
            ) + changes,
        )

    private fun account(tenant: Tenant): UUID =
        insert(
            "settlement_account",
            tenant,
            mapOf(
                "code" to "MAIN",
                "name" to "Main",
                "kind" to "BANK",
                "branch_id" to tenant.branch,
                "currency_code" to "KES",
                "mapping_set_id" to tenant.mappingSet,
                "gl_account_id" to tenant.glAccount,
                "statement_expected" to false,
                "status" to "PENDING",
                "proposed_by" to tenant.maker,
                "proposed_at" to now,
                "updated_at" to now,
            ),
        )

    private fun insert(
        table: String,
        tenant: Tenant,
        row: Map<String, Any?>,
    ): UUID {
        val id = uuidV7()
        val values =
            row + mapOf("id" to id, "organisation_id" to tenant.id, "created_at" to now)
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
        val DAY: LocalDate = LocalDate.of(2027, 1, 1)
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
    }
}
