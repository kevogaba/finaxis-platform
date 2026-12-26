package com.finaxis.platform.member.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BYLAW_PARAMETER
import com.finaxis.platform.jooq.tables.references.BYLAW_POLICY_VERSION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The tables `V77` creates (#534; ERD "By-laws"): the constraints, each refusal by name and
 * SQLSTATE, and the application role's privileges. Every row is written through the application's
 * connection, so the privilege assertions exercise the role production runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BylawSchemaIntegrationTests(
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val proposer = uuidV7()
    private val approver = uuidV7()

    @Test
    fun `one version is pending per tenant and numbers are unique`() {
        val org = organisation("pending")
        insert(org, 1)

        assertRefused("uq_bylaw_policy_version_pending", UNIQUE_VIOLATION) { insert(org, 2) }
        insert(org, 2, Row(status = "REJECTED", reason = "No"))
        assertRefused("uq_bylaw_policy_version_number", UNIQUE_VIOLATION) {
            insert(org, 2, Row(status = "WITHDRAWN", decidedBy = proposer))
        }
        insert(organisation("other"), 1)
    }

    @Test
    fun `approved and superseded windows of a tenant never overlap`() {
        val org = organisation("overlap")
        insert(org, 1, Row(status = "SUPERSEDED", to = FIRST.plusDays(9)))
        insert(org, 2, Row(status = "APPROVED", from = FIRST.plusDays(10)))

        assertRefused("ex_bylaw_policy_version_no_overlap", EXCLUSION_VIOLATION) {
            insert(org, 3, Row(status = "APPROVED", from = FIRST.plusDays(20)))
        }
        // A pending or rejected row is outside the predicate.
        insert(org, 3, Row(from = FIRST.plusDays(20)))
    }

    @Test
    fun `the decision, the withdrawal and the reason are checked`() {
        val org = organisation("decision")
        assertRefused("chk_bylaw_policy_version_withdrawn", CHECK_VIOLATION) {
            insert(org, 1, Row(status = "WITHDRAWN", decidedBy = approver))
        }
        assertRefused("chk_bylaw_policy_version_decision", CHECK_VIOLATION) {
            insert(org, 1, Row(status = "PENDING", decidedBy = approver))
        }
        assertRefused("chk_bylaw_policy_version_decision_reason", CHECK_VIOLATION) {
            insert(org, 1, Row(status = "REJECTED"))
        }
        assertRefused("chk_bylaw_policy_version_decision_reason", CHECK_VIOLATION) {
            insert(org, 1, Row(status = "REJECTED", reason = "   "))
        }
        assertRefused("chk_bylaw_policy_version_decision_reason", CHECK_VIOLATION) {
            insert(org, 1, Row(status = "REJECTED", reason = "x".repeat(501)))
        }
        assertRefused("chk_bylaw_policy_version_superseded_closed", CHECK_VIOLATION) {
            insert(org, 1, Row(status = "SUPERSEDED"))
        }
        assertRefused("chk_bylaw_policy_version_window", CHECK_VIOLATION) {
            insert(org, 1, Row(status = "APPROVED", to = FIRST.minusDays(1)))
        }
        assertRefused("chk_bylaw_policy_version_number", CHECK_VIOLATION) { insert(org, 0) }
    }

    /** `V102` moved the second person to the tenant's switch, enforced by the service. */
    @Test
    fun `the schema allows a proposer's own decision`() {
        insert(organisation("self"), 1, Row(status = "APPROVED", decidedBy = proposer))
    }

    @Test
    fun `a parameter belongs to a version of its own tenant and its key is stated once`() {
        val org = organisation("parameter")
        val version = insert(org, 1)
        parameter(org, version, "dormancy_months")

        assertRefused("uq_bylaw_parameter_key", UNIQUE_VIOLATION) {
            parameter(org, version, "dormancy_months")
        }
        assertRefused("fk_bylaw_parameter_version", FOREIGN_KEY_VIOLATION) {
            parameter(organisation("foreign"), version, "exit_notice_days")
        }
        assertRefused("chk_bylaw_parameter_key", CHECK_VIOLATION) {
            parameter(org, version, "Bad Key")
        }
    }

    @Test
    fun `the application role rewrites no identity column, no value and deletes nothing`() {
        val org = organisation("grants")
        val version = insert(org, 1)
        parameter(org, version, "dormancy_months")

        assertPrivilegeRefused("an update of the proposer") {
            dsl
                .update(BYLAW_POLICY_VERSION)
                .set(BYLAW_POLICY_VERSION.PROPOSED_BY, approver)
                .where(BYLAW_POLICY_VERSION.ID.eq(version))
                .execute()
        }
        assertPrivilegeRefused("an update of the start") {
            dsl
                .update(BYLAW_POLICY_VERSION)
                .set(BYLAW_POLICY_VERSION.EFFECTIVE_FROM, FIRST.plusDays(1))
                .where(BYLAW_POLICY_VERSION.ID.eq(version))
                .execute()
        }
        assertPrivilegeRefused("a delete of a version") {
            dsl
                .deleteFrom(
                    BYLAW_POLICY_VERSION,
                ).where(BYLAW_POLICY_VERSION.ID.eq(version))
                .execute()
        }
        assertPrivilegeRefused("an update of a value") {
            dsl
                .update(BYLAW_PARAMETER)
                .set(BYLAW_PARAMETER.PARAMETER_KEY, "exit_notice_days")
                .where(BYLAW_PARAMETER.ORGANISATION_ID.eq(org))
                .execute()
        }
        assertPrivilegeRefused("a delete of a parameter") {
            dsl.deleteFrom(BYLAW_PARAMETER).where(BYLAW_PARAMETER.ORGANISATION_ID.eq(org)).execute()
        }
    }

    private fun organisation(label: String): UUID {
        val admin = tenants.createPlatformOperator("BL-SCHEMA-admin")
        return withRequestContext {
            tenants.createActiveOrganisation("BL-SCHEMA-$label", admin)
        }
    }

    /** The columns a test may vary; a decided status is decided by [decidedBy]. */
    private data class Row(
        val status: String = "PENDING",
        val from: LocalDate = FIRST,
        val to: LocalDate? = null,
        val decidedBy: UUID? = null,
        val reason: String? = null,
    )

    private fun insert(
        organisation: UUID,
        number: Int,
        row: Row = Row(),
    ): UUID {
        val decidedBy = row.decidedBy ?: approver.takeIf { row.status != "PENDING" }
        val status = row.status
        val from = row.from
        val to = row.to
        val reason = row.reason
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(BYLAW_POLICY_VERSION)
            .set(BYLAW_POLICY_VERSION.ID, id)
            .set(BYLAW_POLICY_VERSION.ORGANISATION_ID, organisation)
            .set(BYLAW_POLICY_VERSION.VERSION_NUMBER, number)
            .set(BYLAW_POLICY_VERSION.STATUS, status)
            .set(BYLAW_POLICY_VERSION.EFFECTIVE_FROM, from)
            .set(BYLAW_POLICY_VERSION.EFFECTIVE_TO, to)
            .set(BYLAW_POLICY_VERSION.PROPOSED_BY, proposer)
            .set(BYLAW_POLICY_VERSION.PROPOSED_AT, now)
            .set(BYLAW_POLICY_VERSION.DECIDED_BY, decidedBy)
            .set(BYLAW_POLICY_VERSION.DECIDED_AT, decidedBy?.let { now })
            .set(BYLAW_POLICY_VERSION.DECISION_REASON, reason)
            .set(BYLAW_POLICY_VERSION.CREATED_AT, now)
            .set(BYLAW_POLICY_VERSION.UPDATED_AT, now)
            .execute()
        return id
    }

    private fun parameter(
        organisation: UUID,
        version: UUID,
        key: String,
    ) {
        dsl
            .insertInto(BYLAW_PARAMETER)
            .set(BYLAW_PARAMETER.ORGANISATION_ID, organisation)
            .set(BYLAW_PARAMETER.POLICY_VERSION_ID, version)
            .set(BYLAW_PARAMETER.PARAMETER_KEY, key)
            .set(BYLAW_PARAMETER.VALUE, DSL.field("'1'::jsonb", JSONB::class.java))
            .set(BYLAW_PARAMETER.CREATED_AT, OffsetDateTime.now())
            .execute()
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
        val FIRST: LocalDate = LocalDate.of(2098, 1, 1)
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val EXCLUSION_VIOLATION = "23P01"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
