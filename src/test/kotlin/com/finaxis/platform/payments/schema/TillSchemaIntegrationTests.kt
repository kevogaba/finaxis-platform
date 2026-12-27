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
 * The tables `V114` creates (#570; ERD "Tills and cash"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TillSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = PaymentFixture(context, dsl)
    private val now = OffsetDateTime.now()

    @Test
    fun `a till's code is used once and a branch has one active vault`() {
        val tenant = fixture.tenant()
        till(tenant)
        till(tenant, "code" to "VAULT", "kind" to "VAULT")
        assertRefused("uq_till_code", UNIQUE) { till(tenant, "status" to "CLOSED") }
        assertRefused("uq_till_active_vault", UNIQUE) {
            till(tenant, "code" to "VAULT-2", "kind" to "VAULT")
        }
        till(tenant, "code" to "VAULT-3", "kind" to "VAULT", "status" to "CLOSED")
    }

    @Test
    fun `the columns of a till are bounded and a closed one holds nothing`() {
        val tenant = fixture.tenant()
        listOf(
            "code" to ("code" to "till"),
            "code" to ("code" to "T".repeat(21)),
            "name" to ("name" to " "),
            "kind" to ("kind" to "SAFE"),
            "currency" to ("currency_code" to "kes"),
            "cash_limit" to ("cash_limit" to null),
            "cash_limit" to ("cash_limit" to BigDecimal.ZERO),
            "cash_balance" to ("cash_balance" to BigDecimal("-1")),
            "status" to ("status" to "OPEN"),
        ).forEach { (suffix, change) ->
            assertRefused("chk_till_$suffix", CHECK) { till(tenant, change) }
        }
        assertRefused("chk_till_cash_balance", CHECK) {
            till(tenant, "status" to "CLOSED", "cash_balance" to BigDecimal.ONE)
        }
        assertRefused("fk_till_branch", FOREIGN_KEY) {
            till(tenant, "branch_id" to fixture.tenant().branch)
        }
    }

    @Test
    fun `one person has one session a day and a till one that is not closed`() {
        val tenant = fixture.tenant()
        val till = till(tenant)
        session(tenant, till)
        assertRefused("uq_till_session_open_till", UNIQUE) {
            session(tenant, till, "teller_user_id" to tenant.checker)
        }
        assertRefused("uq_till_session_teller_day", UNIQUE) {
            session(tenant, till(tenant, "code" to "TILL-2"))
        }
    }

    @Test
    fun `what a session was counted as is stated whole and adds up`() {
        val tenant = fixture.tenant()
        val till = till(tenant)
        val counted = counted()
        val short = counted + mapOf("counted_closing" to BigDecimal("90"), "variance" to MINUS_TEN)
        val waiting = short + mapOf("variance_status" to "PENDING", "variance_reason" to "Short")
        listOf(
            "status" to counted + ("status" to "DONE"),
            "counted" to mapOf("status" to "BALANCING"),
            "counted" to counted + ("status" to "OPEN"),
            "counted" to counted + ("denomination_counts" to null),
            "amounts" to counted + ("counted_closing" to BigDecimal("90")),
            "denominations" to counted + ("denomination_counts" to JSONB.jsonb("{}")),
            "variance" to short,
            "variance" to waiting + ("variance_reason" to null),
            "variance" to counted + mapOf("variance_status" to "PENDING", "variance_reason" to "x"),
            "variance_decision" to waiting + ("variance_status" to "APPROVED"),
            "variance_decision" to waiting + ("variance_self_approved" to true),
            "variance_reason" to waiting + ("variance_reason" to " "),
            "closed" to counted + ("status" to "CLOSED"),
            "closed_settled" to waiting + mapOf("status" to "CLOSED", "closed_at" to now),
            "reopened" to mapOf("reopened_by" to tenant.checker),
            "reopened" to reopened(tenant.maker),
            "reopen_reason" to reopened(tenant.checker) + ("reopen_reason" to " "),
        ).forEach { (suffix, row) ->
            assertRefused("chk_till_session_$suffix", CHECK) {
                session(tenant, till, *row.toList().toTypedArray())
            }
        }
        session(tenant, till, *waiting.toList().toTypedArray())
    }

    @Test
    fun `a transfer has two ends, a second person and one arrival`() {
        val tenant = fixture.tenant()
        val ends = till(tenant) to till(tenant, "code" to "VAULT", "kind" to "VAULT")
        val decided = mapOf("decided_by" to tenant.checker, "decided_at" to now)
        val own = mapOf("decided_by" to tenant.maker, "decided_at" to now)
        val approved = decided + ("status" to "APPROVED")
        listOf(
            "ends" to mapOf("to_till_id" to null),
            "ends" to mapOf("to_till_id" to ends.first),
            "amount" to mapOf("amount" to BigDecimal.ZERO),
            "request_reason" to mapOf("request_reason" to " "),
            "status" to decided + ("status" to "DONE"),
            "decision" to mapOf("status" to "APPROVED"),
            "decision" to decided,
            "second_actor" to own + mapOf("status" to "REJECTED", "decision_reason" to "No"),
            "self_approved" to own + ("status" to "APPROVED"),
            "self_approved" to approved + ("self_approved" to true),
            "withdrawn" to decided + ("status" to "WITHDRAWN"),
            "decision_reason" to decided + ("status" to "REJECTED"),
            "decision_reason" to approved + ("decision_reason" to "Fine"),
            "external_reference" to approved + ("external_reference" to " "),
            "sent" to approved + ("status" to "SENT"),
            "received" to approved + ("status" to "RECEIVED"),
            "received" to approved + ("received_by" to tenant.checker),
            "cancelled" to approved + ("status" to "CANCELLED"),
            "cancelled" to approved + ("cancel_reason" to "No"),
            "cancel_reason" to
                approved +
                mapOf(
                    "status" to "CANCELLED",
                    "cancelled_by" to tenant.checker,
                    "cancelled_at" to now,
                    "cancel_reason" to " ",
                ),
        ).forEach { (suffix, row) ->
            assertRefused("chk_cash_transfer_$suffix", CHECK) { transfer(tenant, ends, row) }
        }
        transfer(tenant, ends, own + mapOf("status" to "APPROVED", "self_approved" to true))
        assertRefused("fk_cash_transfer_to_till", FOREIGN_KEY) {
            transfer(tenant, ends, mapOf("to_till_id" to till(fixture.tenant())))
        }
    }

    @Test
    fun `the application role never rewrites what was asked, held or moved`() {
        val tenant = fixture.tenant()
        val till = till(tenant)
        val other = till(tenant, "code" to "TILL-2")
        session(tenant, till)
        transfer(tenant, till to other, emptyMap())
        listOf(
            "till" to "branch_id",
            "till" to "kind",
            "till_session" to "teller_user_id",
            "till_session" to "opening_balance",
            "till_movement" to "amount",
            "cash_transfer" to "amount",
            "cash_transfer" to "to_till_id",
        ).forEach { (table, column) ->
            assertPrivilegeRefused("an update of $table.$column") {
                val field = DSL.field(DSL.name(column), String::class.java)
                dsl.update(DSL.table(DSL.name(table))).set(field, field).execute()
            }
        }
        listOf("till", "till_session", "till_movement", "cash_transfer").forEach { table ->
            assertPrivilegeRefused("a delete from $table") {
                dsl.deleteFrom(DSL.table(DSL.name(table))).execute()
            }
        }
    }

    private fun till(
        tenant: Tenant,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "till",
            tenant,
            mapOf<String, Any?>(
                "branch_id" to tenant.branch,
                "code" to "TILL-1",
                "name" to "Counter",
                "kind" to "TILL",
                "currency_code" to "KES",
                "cash_limit" to BigDecimal("1000"),
                "status" to "ACTIVE",
            ) + changes,
        )

    private fun session(
        tenant: Tenant,
        till: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "till_session",
            tenant,
            mapOf<String, Any?>(
                "till_id" to till,
                "teller_user_id" to tenant.maker,
                "business_date" to LocalDate.EPOCH,
                "status" to "OPEN",
                "opening_balance" to BigDecimal.ZERO,
            ) + changes,
        )

    private fun transfer(
        tenant: Tenant,
        ends: Pair<UUID, UUID>,
        changes: Map<String, Any?>,
    ): UUID =
        insert(
            "cash_transfer",
            tenant,
            mapOf<String, Any?>(
                "from_till_id" to ends.first,
                "to_till_id" to ends.second,
                "amount" to BigDecimal("100"),
                "status" to "PENDING",
                "proposed_by" to tenant.maker,
                "proposed_at" to now,
            ) + changes,
        )

    /** A session counted at exactly what it should hold. */
    private fun counted(): Map<String, Any?> =
        mapOf(
            "status" to "BALANCING",
            "expected_closing" to BigDecimal("100"),
            "counted_closing" to BigDecimal("100"),
            "denomination_counts" to JSONB.jsonb("[]"),
            "variance" to BigDecimal.ZERO,
        )

    private fun reopened(by: UUID): Map<String, Any?> =
        mapOf("reopened_by" to by, "reopened_at" to now, "reopen_reason" to "Late member")

    private fun insert(
        table: String,
        tenant: Tenant,
        row: Map<String, Any?>,
    ): UUID {
        val id = uuidV7()
        val values =
            row +
                mapOf(
                    "id" to id,
                    "organisation_id" to tenant.id,
                    "created_at" to now,
                    "updated_at" to now,
                )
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
        val MINUS_TEN = BigDecimal("-10")
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
    }
}
