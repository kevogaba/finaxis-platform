package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_CLOSE_REQUEST
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `V47` (#379, ADR 0048): every constraint of `fiscal_period_close_request` refuses the row it
 * exists for, by name, and the application role keeps exactly the privileges the migration grants
 * (`SELECT`, `INSERT`, and `UPDATE` on the decision columns only).
 *
 * Inserted through the application's own connection, which holds `INSERT` on every column, so each
 * refusal is the constraint's and not a privilege's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FiscalPeriodCloseRequestSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a sound pending request and each terminal state are accepted`() {
        val tenant = fixture.createTenant("close-request-sound")
        insert(tenant)
        insert(tenant, status = "APPROVED", decidedBy = CHECKER)
        insert(tenant, status = "REJECTED", decidedBy = CHECKER, decisionReason = "Not yet")
        insert(tenant, status = "WITHDRAWN", decidedBy = MAKER)
        assertEquals(
            4,
            dsl.fetchCount(
                FISCAL_PERIOD_CLOSE_REQUEST,
                FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID.eq(tenant.organisationId),
            ),
        )
    }

    @Test
    fun `at most one request per period is pending`() {
        val tenant = fixture.createTenant("close-request-pending")
        insert(tenant)
        assertViolates("uq_fiscal_period_close_request_pending") { insert(tenant) }
        // A decided request does not count: the period may be asked about again.
        insert(tenant, status = "WITHDRAWN", decidedBy = MAKER)
    }

    @Test
    fun `the status, the decision and the reasons are constrained`() {
        val tenant = fixture.createTenant("close-request-checks")
        assertViolates("chk_fiscal_period_close_request_status") {
            insert(tenant, status = "CLOSED", decidedBy = CHECKER)
        }
        assertViolates("chk_fiscal_period_close_request_decision") {
            insert(tenant, decidedBy = CHECKER)
        }
        assertViolates("chk_fiscal_period_close_request_decision") {
            insert(tenant, status = "APPROVED")
        }
        // Half a decision is refused as well. A checker with no time is not a decision, and a time
        // with no checker would also slip past the second-actor CHECK, whose comparison with a
        // NULL decided_by is NULL and so passes (#414 review).
        assertViolates("chk_fiscal_period_close_request_decision") {
            insert(tenant, status = "APPROVED", decidedBy = CHECKER, recordDecidedAt = false)
        }
        assertViolates("chk_fiscal_period_close_request_decision") {
            insert(tenant, status = "APPROVED", recordDecidedAt = true)
        }
        assertViolates("chk_fiscal_period_close_request_reason") {
            insert(tenant, requestReason = "   ")
        }
        assertViolates("chk_fiscal_period_close_request_reason") {
            insert(tenant, requestReason = "x".repeat(MAX_REASON + 1))
        }
        assertViolates("chk_fiscal_period_close_request_decision_reason") {
            insert(tenant, status = "REJECTED", decidedBy = CHECKER)
        }
        assertViolates("chk_fiscal_period_close_request_decision_reason") {
            insert(tenant, status = "APPROVED", decidedBy = CHECKER, decisionReason = "Fine")
        }
        assertViolates("chk_fiscal_period_close_request_decision_reason") {
            insert(tenant, status = "REJECTED", decidedBy = CHECKER, decisionReason = " ")
        }
    }

    @Test
    fun `the requester never approves or rejects, and only the requester withdraws`() {
        val tenant = fixture.createTenant("close-request-actors")
        assertViolates("chk_fiscal_period_close_request_second_actor") {
            insert(tenant, status = "APPROVED", decidedBy = MAKER)
        }
        assertViolates("chk_fiscal_period_close_request_second_actor") {
            insert(tenant, status = "REJECTED", decidedBy = MAKER, decisionReason = "Mine")
        }
        assertViolates("chk_fiscal_period_close_request_withdrawn_by_requester") {
            insert(tenant, status = "WITHDRAWN", decidedBy = CHECKER)
        }
    }

    @Test
    fun `a request names a period of its own tenant`() {
        val tenant = fixture.createTenant("close-request-tenant")
        val other = fixture.createTenant("close-request-tenant-other")
        assertViolates("fk_fiscal_period_close_request_period") {
            insert(tenant.copy(fiscalPeriodId = other.fiscalPeriodId))
        }
    }

    @Test
    fun `the application cannot rewrite who asked, for what or why, nor delete a request`() {
        val tenant = fixture.createTenant("close-request-privileges")
        val id = insert(tenant)
        listOf(
            FISCAL_PERIOD_CLOSE_REQUEST.REQUESTED_BY to CHECKER,
            FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID to UUID.randomUUID(),
            FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID to UUID.randomUUID(),
        ).forEach { (column, value) ->
            assertPrivilegeRefused("updating ${column.name}") {
                dsl
                    .update(FISCAL_PERIOD_CLOSE_REQUEST)
                    .set(column, value)
                    .where(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(id))
                    .execute()
            }
        }
        assertPrivilegeRefused("rewriting the request reason") {
            dsl
                .update(FISCAL_PERIOD_CLOSE_REQUEST)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.REQUEST_REASON, "Rewritten")
                .where(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(id))
                .execute()
        }
        assertPrivilegeRefused("deleting a request") {
            dsl
                .deleteFrom(FISCAL_PERIOD_CLOSE_REQUEST)
                .where(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(id))
                .execute()
        }
        // The decision columns are the application's to write, and a FOR UPDATE read with them.
        dsl
            .selectFrom(FISCAL_PERIOD_CLOSE_REQUEST)
            .where(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(id))
            .forUpdate()
            .fetchSingle()
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun insert(
        tenant: Tenant,
        status: String = "PENDING",
        requestReason: String = "Month end",
        decidedBy: UUID? = null,
        decisionReason: String? = null,
        recordDecidedAt: Boolean = decidedBy != null,
    ): UUID {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .insertInto(FISCAL_PERIOD_CLOSE_REQUEST)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.ORGANISATION_ID, tenant.organisationId)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID, tenant.fiscalPeriodId)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.STATUS, status)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.CLOSE_BEFORE_PERIOD_END, false)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.REQUEST_REASON, requestReason)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.REQUESTED_BY, MAKER)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.REQUESTED_AT, now)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.DECIDED_BY, decidedBy)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.DECIDED_AT, now.takeIf { recordDecidedAt })
                .set(FISCAL_PERIOD_CLOSE_REQUEST.DECISION_REASON, decisionReason)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.CREATED_AT, now)
                .set(FISCAL_PERIOD_CLOSE_REQUEST.UPDATED_AT, now)
                .returning(FISCAL_PERIOD_CLOSE_REQUEST.ID)
                .fetchSingle()
                .id,
        )
    }

    private companion object {
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val CHECKER: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        const val MAX_REASON = 500
    }
}
