package com.finaxis.platform.iam.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.AUTHORITY_LIMIT
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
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
 * The table `V63` creates (#508, ADR 0060 D10 and W5; ERD "Column definitions for the #508
 * table"): its CHECKs, the generated subject key, the unique and exclusion constraints, the foreign
 * keys and the application role's privileges.
 *
 * Every row is written through the application's connection, so the privilege assertions exercise
 * the role production runs as. The table is addressed through its generated jOOQ reference
 * (`AUTHORITY_LIMIT`), so a column the migration renames fails to compile here. Each test creates
 * its own tenants (label prefix `AL-SCHEMA`) and asserts only on them.
 *
 * Each refusal asserts the constraint it names and the SQLSTATE, both exactly
 * ([assertRefused]), and each shape is built so that exactly one constraint can fire, so the name
 * in the failure is the one under test.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AuthorityLimitSchemaIntegrationTests(
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `subject_key is the role or the user and the subject shape is checked`() {
        val s = scene("AL-SCHEMA-subject")
        assertEquals(s.role, subjectKeyOf(insertLimit(s)), "a role limit keys on the role")

        val userLimit =
            insertLimit(
                s,
                "subject_type" to "USER",
                "role_id" to null,
                "user_id" to s.approver,
                "operation_class" to "JOURNAL_REVERSE",
            )
        assertEquals(s.approver, subjectKeyOf(userLimit), "a user limit keys on the user")

        assertRefused("chk_authority_limit_subject", CHECK_VIOLATION) {
            insertLimit(s, "user_id" to s.approver, "operation_class" to "JOURNAL_REVERSE")
        }
        assertRefused("chk_authority_limit_subject", CHECK_VIOLATION) {
            insertLimit(s, "subject_type" to "USER", "user_id" to null)
        }
        assertRefused("chk_authority_limit_subject", CHECK_VIOLATION) {
            insertLimit(s, "subject_type" to "GROUP")
        }
    }

    @Test
    fun `class, currency, amount and window are checked`() {
        val s = scene("AL-SCHEMA-shape")
        assertRefused("chk_authority_limit_operation_class", CHECK_VIOLATION) {
            insertLimit(s, "operation_class" to "journal_approve")
        }
        assertRefused("chk_authority_limit_currency", CHECK_VIOLATION) {
            insertLimit(s, "currency_code" to "kes")
        }
        assertRefused("chk_authority_limit_amount", CHECK_VIOLATION) {
            insertLimit(s, "max_amount" to BigDecimal("-1"))
        }
        assertRefused("chk_authority_limit_window", CHECK_VIOLATION) {
            insertLimit(s, "effective_to" to FIRST.minusDays(1))
        }
    }

    @Test
    fun `a zero limit is a valid limit`() {
        val s = scene("AL-SCHEMA-zero")
        val zero = insertLimit(s, "max_amount" to BigDecimal("0.000000"))

        assertEquals(
            0,
            BigDecimal.ZERO.compareTo(
                dsl
                    .select(MAX_AMOUNT)
                    .from(AUTHORITY_LIMIT)
                    .where(ID.eq(zero))
                    .fetchSingle()
                    .value1()!!,
            ),
        )
    }

    @Test
    fun `one pending request per subject, class and currency`() {
        val s = scene("AL-SCHEMA-pending")
        insertLimit(s)
        assertRefused("uq_authority_limit_pending", UNIQUE_VIOLATION) { insertLimit(s) }
        insertLimit(s, "currency_code" to "EUR")
        insertLimit(s, "operation_class" to "JOURNAL_REVERSE")
    }

    @Test
    fun `a pending request may overlap an approved window`() {
        val s = scene("AL-SCHEMA-pending-overlap")
        insertLimit(s, *approved(s.approver), "effective_from" to FIRST)

        insertLimit(s)
    }

    @Test
    fun `approved windows of one subject, class and currency never overlap`() {
        val s = scene("AL-SCHEMA-overlap")
        val first = insertLimit(s, *approved(s.approver), "effective_from" to FIRST)
        assertRefused("ex_authority_limit_no_overlap", EXCLUSION_VIOLATION) {
            insertLimit(s, *approved(s.approver), "effective_from" to LATER)
        }

        // A supersession closes the predecessor the day before, and the successor then fits.
        update(
            first,
            "status" to "SUPERSEDED",
            "effective_to" to LATER.minusDays(1),
        )
        insertLimit(s, *approved(s.approver), "effective_from" to LATER)

        // A rejected row on the same dates is outside the exclusion predicate.
        insertLimit(
            s,
            "status" to "REJECTED",
            "decided_by" to s.approver,
            "decided_at" to now(),
            "decision_reason" to "Not yet",
            "effective_from" to FIRST,
        )
    }

    @Test
    fun `a superseded limit is closed and a second person decides`() {
        val s = scene("AL-SCHEMA-closed")
        assertRefused("chk_authority_limit_superseded_closed", CHECK_VIOLATION) {
            insertLimit(
                s,
                "status" to "SUPERSEDED",
                "decided_by" to s.approver,
                "decided_at" to now(),
            )
        }
        assertRefused("chk_authority_limit_second_actor", CHECK_VIOLATION) {
            insertLimit(s, *approved(s.proposer))
        }
    }

    @Test
    fun `a withdrawal is made by the proposer and a rejection names a reason`() {
        val s = scene("AL-SCHEMA-withdraw")
        assertRefused("chk_authority_limit_withdrawn_by_proposer", CHECK_VIOLATION) {
            insertLimit(
                s,
                "status" to "WITHDRAWN",
                "decided_by" to s.approver,
                "decided_at" to now(),
            )
        }
        assertRefused("chk_authority_limit_decision_reason", CHECK_VIOLATION) {
            insertLimit(
                s,
                "status" to "REJECTED",
                "decided_by" to s.approver,
                "decided_at" to now(),
            )
        }
        assertRefused("chk_authority_limit_decision_reason", CHECK_VIOLATION) {
            insertLimit(s, *approved(s.approver), "decision_reason" to "Not allowed")
        }
    }

    @Test
    fun `a rejection reason is one to five hundred characters and holds a non-space`() {
        val s = scene("AL-SCHEMA-reason")
        assertRefused("chk_authority_limit_decision_reason", CHECK_VIOLATION) {
            insertLimit(s, *rejected(s.approver, "   "))
        }
        assertRefused("chk_authority_limit_decision_reason", CHECK_VIOLATION) {
            insertLimit(s, *rejected(s.approver, "x".repeat(MAX_REASON + 1)))
        }
        insertLimit(s, *rejected(s.approver, "x".repeat(MAX_REASON)))
    }

    @Test
    fun `the status is one of the five ERD states`() {
        val s = scene("AL-SCHEMA-status")
        assertRefused("chk_authority_limit_status", CHECK_VIOLATION) {
            insertLimit(
                s,
                "status" to "CANCELLED",
                "decided_by" to s.approver,
                "decided_at" to now(),
            )
        }
    }

    @Test
    fun `the row version is never negative`() {
        val s = scene("AL-SCHEMA-version")
        assertRefused("chk_authority_limit_version", CHECK_VIOLATION) {
            insertLimit(s, "row_version" to -1L)
        }
    }

    @Test
    fun `a pending limit may not carry a decision`() {
        val s = scene("AL-SCHEMA-decision")
        assertRefused("chk_authority_limit_decision", CHECK_VIOLATION) {
            insertLimit(s, "decided_at" to now())
        }
    }

    @Test
    fun `a limit names a role and a user of its own organisation`() {
        val s = scene("AL-SCHEMA-fk")
        val other = scene("AL-SCHEMA-foreign")
        assertRefused("fk_authority_limit_role", FOREIGN_KEY_VIOLATION) {
            insertLimit(s, "role_id" to other.role)
        }
        assertRefused("fk_authority_limit_user", FOREIGN_KEY_VIOLATION) {
            insertLimit(s, "subject_type" to "USER", "role_id" to null, "user_id" to uuidV7())
        }
    }

    @Test
    fun `a limit belongs to an organisation that exists`() {
        val s = scene("AL-SCHEMA-organisation")
        // A user limit, so only the organisation key can refuse: no composite role key is involved.
        assertRefused("fk_authority_limit_organisation", FOREIGN_KEY_VIOLATION) {
            insertLimit(
                s,
                "organisation_id" to uuidV7(),
                "subject_type" to "USER",
                "role_id" to null,
                "user_id" to s.approver,
            )
        }
    }

    @Test
    fun `the application role cannot rewrite the subject, class, currency, amount or start`() {
        val s = scene("AL-SCHEMA-grant")
        val pending = insertLimit(s)
        assertPrivilegeRefused("rewriting a limit's amount") {
            update(pending, "max_amount" to BigDecimal("999"))
        }
        assertPrivilegeRefused("rewriting a limit's currency") {
            update(pending, "currency_code" to "EUR")
        }
        assertPrivilegeRefused("moving a limit's start") {
            update(pending, "effective_from" to LATER)
        }
        assertPrivilegeRefused("rewriting a limit's subject") {
            update(pending, "role_id" to s.approver)
        }
        assertPrivilegeRefused("rewriting who proposed a limit") {
            update(pending, "proposed_by" to s.approver)
        }
        assertPrivilegeRefused("deleting a limit") {
            dsl.deleteFrom(AUTHORITY_LIMIT).where(ID.eq(pending)).execute()
        }
    }

    @Test
    fun `the application role may withdraw a request and move its window's end`() {
        val s = scene("AL-SCHEMA-allowed")
        val pending = insertLimit(s)
        update(
            pending,
            "status" to "WITHDRAWN",
            "decided_by" to s.proposer,
            "decided_at" to now(),
            "effective_to" to LATER,
        )
        assertEquals(
            "WITHDRAWN",
            dsl
                .select(STATUS)
                .from(AUTHORITY_LIMIT)
                .where(ID.eq(pending))
                .fetchSingle()
                .value1(),
        )
    }

    /** One tenant with its TENANT_ADMIN role and a proposer and a second approver. */
    private class Scene(
        val organisation: UUID,
        val role: UUID,
        val proposer: UUID,
        val approver: UUID,
    )

    private fun scene(label: String): Scene {
        val proposer = tenants.createPlatformOperator("$label-proposer")
        val organisation = tenants.createActiveOrganisation(label, proposer)
        val approver = tenants.createPlatformOperator("$label-approver")
        tenants.grantTenantAdmin(organisation, approver)
        val role =
            dsl
                .select(ROLE.ID)
                .from(ROLE)
                .where(ROLE.ORGANISATION_ID.eq(organisation))
                .and(ROLE.ROLE_CODE.eq("TENANT_ADMIN"))
                .fetchSingle(ROLE.ID)!!
        return Scene(organisation, role, proposer, approver)
    }

    /** The column defaults of a valid PENDING role limit of [s]; a test changes one to fire one. */
    private fun baseRow(s: Scene): Map<String, Any?> =
        mapOf(
            "organisation_id" to s.organisation,
            "subject_type" to "ROLE",
            "role_id" to s.role,
            "user_id" to null,
            "operation_class" to "JOURNAL_APPROVE",
            "currency_code" to "KES",
            "max_amount" to BigDecimal("100.000000"),
            "effective_from" to FIRST,
            "effective_to" to null,
            "status" to "PENDING",
            "proposed_by" to s.proposer,
            "proposed_at" to now(),
            "decided_by" to null,
            "decided_at" to null,
            "decision_reason" to null,
            "created_at" to now(),
            "created_by" to s.proposer,
            "updated_at" to now(),
            "updated_by" to s.proposer,
            "row_version" to 0L,
        )

    /** The decision columns of an APPROVED limit decided by [by]. */
    private fun approved(by: UUID): Array<Pair<String, Any?>> =
        arrayOf<Pair<String, Any?>>(
            "status" to "APPROVED",
            "decided_by" to by,
            "decided_at" to now(),
        )

    /** The decision columns of a REJECTED limit decided by [by] for [reason]. */
    private fun rejected(
        by: UUID,
        reason: String,
    ): Array<Pair<String, Any?>> =
        arrayOf<Pair<String, Any?>>(
            "status" to "REJECTED",
            "decided_by" to by,
            "decided_at" to now(),
            "decision_reason" to reason,
        )

    /** Inserts one limit through the application role; the id is the column default. */
    private fun insertLimit(
        s: Scene,
        vararg overrides: Pair<String, Any?>,
    ): UUID {
        val values = baseRow(s) + overrides
        return dsl
            .insertInto(AUTHORITY_LIMIT)
            .columns(values.keys.map { DSL.field(DSL.name(it)) })
            .values(values.values.map { DSL.value(it) })
            .returning(ID)
            .fetchOne()
            ?.get(ID) ?: error("the limit insert returned no id")
    }

    /** Updates one limit through the application role. */
    private fun update(
        id: UUID,
        vararg values: Pair<String, Any?>,
    ) {
        dsl
            .update(AUTHORITY_LIMIT)
            .set(values.associate { DSL.field(DSL.name(it.first)) to DSL.value(it.second) })
            .where(ID.eq(id))
            .execute()
    }

    private fun subjectKeyOf(limit: UUID): UUID? =
        dsl
            .select(SUBJECT_KEY)
            .from(AUTHORITY_LIMIT)
            .where(ID.eq(limit))
            .fetchSingle()
            .value1()

    private fun now(): OffsetDateTime = OffsetDateTime.now()

    /**
     * Asserts that [block] is refused by the constraint named [constraint], with the SQLSTATE
     * [sqlState]. Both are exact: the shared `assertViolates` matches a substring, which lets a
     * longer name pass, so this helper reads the server's own constraint name from the driver.
     */
    private fun assertRefused(
        constraint: String,
        sqlState: String,
        block: () -> Unit,
    ) {
        val failure =
            try {
                block()
                fail("expected $constraint to refuse this row, but the statement succeeded")
            } catch (ex: DataAccessException) {
                ex
            }
        val server =
            generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<PSQLException>()
                .firstOrNull()
                ?.serverErrorMessage
        assertEquals(
            constraint,
            server?.getConstraint(),
            "the violated constraint, but the failure was: ${failure.mostSpecificCause.message}",
        )
        assertEquals(
            sqlState,
            server?.getSQLState(),
            "the SQLSTATE of the refusal by $constraint",
        )
    }

    private companion object {
        val ID = AUTHORITY_LIMIT.ID
        val SUBJECT_KEY = AUTHORITY_LIMIT.SUBJECT_KEY
        val STATUS = AUTHORITY_LIMIT.STATUS
        val MAX_AMOUNT = AUTHORITY_LIMIT.MAX_AMOUNT

        /** Dates in 2095 keep these rows clear of anything a real tenant holds. */
        val FIRST: LocalDate = LocalDate.of(2095, 1, 1)
        val LATER: LocalDate = LocalDate.of(2095, 6, 1)

        /** The longest decision reason the CHECK admits (ERD). */
        const val MAX_REASON = 500

        /** SQLSTATE `23514`, `check_violation`. */
        const val CHECK_VIOLATION = "23514"

        /** SQLSTATE `23505`, `unique_violation`. */
        const val UNIQUE_VIOLATION = "23505"

        /** SQLSTATE `23503`, `foreign_key_violation`. */
        const val FOREIGN_KEY_VIOLATION = "23503"

        /** SQLSTATE `23P01`, `exclusion_violation`. */
        const val EXCLUSION_VIOLATION = "23P01"
    }
}
