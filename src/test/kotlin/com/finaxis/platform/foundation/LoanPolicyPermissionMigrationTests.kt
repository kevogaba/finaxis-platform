package com.finaxis.platform.foundation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `V138`'s permission section, on PostgreSQL (#606, ADR 0069), run again as the owner from its
 * `INSERT INTO permission (` marker, over the organisations an upgraded installation would hold.
 * The rest of `V138` is not re-runnable and is not run.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanPolicyPermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    private val jdbcTemplate: JdbcTemplate = database.ownerJdbcTemplate
    private val organisations = mutableListOf<UUID>()

    /** Re-grants the shared seed roles even when an assertion failed after a revoke. */
    @AfterEach
    fun restoreSharedSeedGrants() {
        runPermissionSection()
    }

    @AfterEach
    fun removeSeededOrganisations() {
        organisations.forEach { organisationId ->
            listOf("role_permission", "role").forEach { table ->
                jdbcTemplate.update(
                    "DELETE FROM $table WHERE organisation_id = ?",
                    organisationId,
                )
            }
            jdbcTemplate.update("DELETE FROM organisation WHERE id = ?", organisationId)
        }
        organisations.clear()
    }

    @Test
    fun `administrators receive the codes and no other seeded role does`() {
        val organisationId = seedOrganisation()
        val tenantAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)
        val customised = seedRole(organisationId, "TENANT_ADMIN_COPY", system = false)
        val auditor = seedRole(organisationId, "TENANT_AUDITOR", system = true)
        val administrators = listOf(tenantAdmin, LOCAL_ADMIN_ROLE, PLATFORM_SUPER_ADMIN)
        administrators.forEach(::revoke)
        administrators.forEach { role -> CODES.forEach { assertFalse(holds(role, it)) } }

        runPermissionSection()

        administrators.forEach { role ->
            CODES.forEach { assertTrue(holds(role, it), "$role holds $it") }
        }
        listOf(customised, auditor, PLATFORM_SUPPORT).forEach { role ->
            CODES.forEach { assertFalse(holds(role, it), "$role does not hold $it") }
        }
    }

    @Test
    fun `a second run changes nothing`() {
        runPermissionSection()
        val first = snapshot()

        runPermissionSection()

        assertEquals(first, snapshot())
    }

    private fun snapshot(): List<Long> =
        listOf("permission", "permission_view_requirement", "role_permission").map {
            count("SELECT COUNT(*) FROM $it")
        }

    private fun count(sql: String): Long = jdbcTemplate.queryForObject(sql, Long::class.java)!!

    private fun holds(
        roleId: String,
        code: String,
    ): Boolean =
        count(
            "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                "ON p.id = rp.permission_id WHERE p.permission_code = '$code' " +
                "AND rp.role_id = '$roleId'::uuid",
        ) > 0L

    private fun revoke(roleId: String) {
        CODES.forEach { code ->
            jdbcTemplate.update(
                "DELETE FROM role_permission WHERE role_id = ?::uuid AND permission_id = " +
                    "(SELECT id FROM permission WHERE permission_code = ?)",
                roleId,
                code,
            )
        }
    }

    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val start = file.indexOf(MARKER)
        assertTrue(start > 0, "the permission section marker exists in $MIGRATION")
        assertEquals(start, file.lastIndexOf(MARKER), "the marker occurs once")
        jdbcTemplate.execute(file.substring(start))
    }

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, activated_at, created_at, updated_at
            ) VALUES (?, ?, 'V138 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V138-" + id.toString().takeLast(12),
        )
        organisations += id
        return id
    }

    private fun seedRole(
        organisationId: UUID,
        roleCode: String,
        system: Boolean,
    ): String {
        val roleId = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO role (
                id, organisation_id, role_code, role_name, system_role, status, created_at,
                updated_at
            ) VALUES (?, ?, ?, ?, ?, 'ACTIVE', NOW(), NOW())
            """.trimIndent(),
            roleId,
            organisationId,
            roleCode,
            roleCode,
            system,
        )
        return roleId.toString()
    }

    private companion object {
        const val MIGRATION = "db/migration/V138__loan_approval_policies.sql"
        const val MARKER = "INSERT INTO permission ("
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE = "77777777-7777-7777-7777-777777777777"
        val CODES =
            listOf(
                "loan_policy.view",
                "loan_policy.propose",
                "loan_policy.approve",
                "loan_insider.view",
                "loan_insider.propose",
                "loan_insider.approve",
                "core_capital.view",
                "core_capital.propose",
                "core_capital.approve",
                "loan.view",
                "loan_finances.view",
                "loan.appraise",
                "loan.recommend",
                "loan.approve",
                "loan.committee_approve",
                "loan.board_approve",
                "loan.disburse",
            )
    }
}
