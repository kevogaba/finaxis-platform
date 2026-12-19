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
 * `V65`'s permission section, on PostgreSQL (#512, ADR 0060 W2, Q12; ERD "Permissions: the
 * `42000000-…` block").
 *
 * Flyway has finished by the time a test runs, so the migration's own run granted nothing to the
 * organisations these tests create. They seed the shapes an upgraded installation holds and run the
 * permission section of the migration file itself, from its `INSERT INTO permission (` marker to
 * the end, as the owner Flyway runs it as. The table part (the table, its CHECKs and the grants on
 * it) is not re-runnable (`CREATE TABLE` without `IF NOT EXISTS`), so it is not run here. The
 * section is re-runnable by design (`ON CONFLICT DO NOTHING`), which is what makes a second run
 * legitimate.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryBindingPermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    /** As the owner, the role Flyway runs `V65` as. */
    private val jdbcTemplate: JdbcTemplate = database.ownerJdbcTemplate

    private val organisations = mutableListOf<UUID>()

    /**
     * Re-grants the shared seed roles (the platform super admin and the local administrator) even
     * when an assertion failed between a revoke and the re-run, so no later class inherits them
     * revoked.
     */
    @AfterEach
    fun restoreSharedSeedGrants() {
        runPermissionSection()
    }

    @AfterEach
    fun removeSeededOrganisations() {
        organisations.forEach { organisationId ->
            jdbcTemplate.update(
                "DELETE FROM role_permission WHERE organisation_id = ?",
                organisationId,
            )
            jdbcTemplate.update("DELETE FROM role WHERE organisation_id = ?", organisationId)
            jdbcTemplate.update("DELETE FROM organisation WHERE id = ?", organisationId)
        }
        organisations.clear()
    }

    @Test
    fun `each code is seeded with its id, kind, scope, risk, module, status and view`() {
        runPermissionSection()

        val rows =
            jdbcTemplate.queryForList(
                "SELECT id::text AS id, permission_code, kind, grant_scope, risk_level, " +
                    "module_code, status FROM permission WHERE id::text LIKE '42000000-%' " +
                    "AND id::text >= '42000000-0000-0000-0000-000000000014' " +
                    "AND id::text <= '42000000-0000-0000-0000-000000000016' ORDER BY id",
            )
        assertEquals(
            listOf(
                listOf(
                    ID_POLICY_VIEW,
                    POLICY_VIEW,
                    "VIEW",
                    "TENANT",
                    "LOW",
                    "regulatory",
                    "ACTIVE",
                ),
                listOf(
                    ID_BINDING_REQUEST,
                    BINDING_REQUEST,
                    "MUTATION",
                    "PLATFORM",
                    "HIGH",
                    "regulatory",
                    "ACTIVE",
                ),
                listOf(
                    ID_BINDING_APPROVE,
                    BINDING_APPROVE,
                    "MUTATION",
                    "PLATFORM",
                    "HIGH",
                    "regulatory",
                    "ACTIVE",
                ),
            ),
            rows.map {
                listOf(
                    it["id"],
                    it["permission_code"],
                    it["kind"],
                    it["grant_scope"],
                    it["risk_level"],
                    it["module_code"],
                    it["status"],
                )
            },
        )
    }

    @Test
    fun `each binding mutation requires the pack view and the profile view requires nothing`() {
        runPermissionSection()

        assertEquals(setOf(PACK_VIEW), requiredViews(BINDING_REQUEST))
        assertEquals(setOf(PACK_VIEW), requiredViews(BINDING_APPROVE))
        assertEquals(emptySet(), requiredViews(POLICY_VIEW))
    }

    @Test
    fun `the platform super admin holds all three codes`() {
        revokeFromRole(PLATFORM_SUPER_ADMIN)
        assertFalse(holdsCode(PLATFORM_SUPER_ADMIN, BINDING_REQUEST))

        runPermissionSection()

        ALL_CODES.forEach { code ->
            assertTrue(holdsCode(PLATFORM_SUPER_ADMIN, code), "the super admin holds $code")
        }
    }

    @Test
    fun `a seeded tenant administrator and the local administrator hold the profile view only`() {
        val organisationId = seedOrganisation()
        val tenantAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)
        val localAdmin = localAdminRole()
        revokeFromRole(localAdmin)
        revokeFromRole(tenantAdmin)
        assertFalse(holdsCode(tenantAdmin, POLICY_VIEW))
        assertFalse(holdsCode(localAdmin, POLICY_VIEW))

        runPermissionSection()

        for (roleId in listOf(tenantAdmin, localAdmin)) {
            assertTrue(holdsCode(roleId, POLICY_VIEW), "role $roleId holds $POLICY_VIEW")
            assertFalse(holdsCode(roleId, BINDING_REQUEST), "role $roleId holds no binding code")
            assertFalse(holdsCode(roleId, BINDING_APPROVE), "role $roleId holds no binding code")
        }
    }

    @Test
    fun `no other seeded role holds a binding code`() {
        val organisationId = seedOrganisation()
        val customisedAdmin = seedRole(organisationId, "TENANT_ADMIN", system = false)
        val auditor = seedRole(organisationId, "TENANT_AUDITOR", system = true)
        val branchManager = seedRole(organisationId, "BRANCH_MANAGER", system = true)
        // Q12: the checker of a binding is a platform person, never a tenant's own approver.
        val accountingApprover = seedRole(organisationId, "ACCOUNTING_APPROVER", system = true)
        val accountingOperator = seedRole(organisationId, "ACCOUNTING_OPERATOR", system = true)

        runPermissionSection()

        listOf(customisedAdmin, auditor, branchManager, accountingApprover, accountingOperator)
            .forEach { roleId ->
                assertFalse(holdsCode(roleId, POLICY_VIEW), "role $roleId holds no profile view")
                assertFalse(holdsCode(roleId, BINDING_REQUEST), "role $roleId holds no request")
                assertFalse(holdsCode(roleId, BINDING_APPROVE), "role $roleId holds no approve")
            }
        ALL_CODES.forEach { code ->
            assertFalse(holdsCode(PLATFORM_SUPPORT, code), "PLATFORM_SUPPORT does not hold $code")
        }
    }

    @Test
    fun `a second run changes nothing`() {
        runPermissionSection()
        val afterFirst = snapshot()

        runPermissionSection()

        assertEquals(afterFirst, snapshot())
    }

    private data class Snapshot(
        val permissions: Long,
        val bindingGrants: Long,
        val requirements: Long,
        val rolePermissions: Long,
    )

    private fun snapshot() =
        Snapshot(
            count(
                "SELECT COUNT(*) FROM permission WHERE permission_code LIKE 'regulatory\\_%'",
            ),
            count(
                "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                    "ON p.id = rp.permission_id WHERE p.permission_code IN " +
                    "('regulatory_policy.view', 'regulatory_binding.request', " +
                    "'regulatory_binding.approve')",
            ),
            count("SELECT COUNT(*) FROM permission_view_requirement"),
            count("SELECT COUNT(*) FROM role_permission"),
        )

    private fun count(sql: String): Long = jdbcTemplate.queryForObject(sql, Long::class.java)!!

    /** The views the catalogue pairs with [code] (`permission_view_requirement`). */
    private fun requiredViews(code: String): Set<String> =
        jdbcTemplate
            .queryForList(
                """
                SELECT v.permission_code
                FROM permission_view_requirement r
                JOIN permission m ON m.id = r.permission_id
                JOIN permission v ON v.id = r.required_view_permission_id
                WHERE m.permission_code = ?
                """.trimIndent(),
                String::class.java,
                code,
            ).filterNotNull()
            .toSet()

    /** Whether the role [roleId] (a UUID or its text) holds [code]. */
    private fun holdsCode(
        roleId: Any,
        code: String,
    ): Boolean =
        count(
            "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                "ON p.id = rp.permission_id WHERE p.permission_code = '$code' " +
                "AND rp.role_id = '$roleId'::uuid",
        ) > 0L

    /** Removes the binding codes from a seeded role, to reproduce one predating them. */
    private fun revokeFromRole(roleId: Any) {
        jdbcTemplate.update(
            "DELETE FROM role_permission WHERE role_id = ?::uuid AND permission_id IN " +
                "(SELECT id FROM permission WHERE permission_code IN " +
                "('regulatory_policy.view', 'regulatory_binding.request', " +
                "'regulatory_binding.approve'))",
            roleId.toString(),
        )
    }

    /** The bootstrap `local-admin` role, as `V65` finds it. */
    private fun localAdminRole(): String =
        jdbcTemplate.queryForObject(
            "SELECT id::text FROM role WHERE role_code = 'local-admin' " +
                "AND organisation_id = '22222222-2222-2222-2222-222222222222'",
            String::class.java,
        ) ?: error("the bootstrap local-admin role is missing")

    /**
     * Runs the permission section of `V65`: from its first `INSERT INTO permission (` to the end
     * of the file. The table part above it is not re-runnable and is not run.
     */
    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val start = file.indexOf(PERMISSION_SECTION_MARKER)
        assertTrue(start > 0, "the permission section marker exists in $MIGRATION")
        assertEquals(
            start,
            file.lastIndexOf(PERMISSION_SECTION_MARKER),
            "the permission section marker occurs once, so the table part is never re-run",
        )
        jdbcTemplate.execute(file.substring(start))
    }

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, activated_at, created_at, updated_at
            ) VALUES (?, ?, 'V65 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V65-" + id.toString().takeLast(TENANT_CODE_SUFFIX),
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
        const val MIGRATION = "db/migration/V65__organisation_regulatory_binding.sql"
        const val PERMISSION_SECTION_MARKER = "INSERT INTO permission ("
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val TENANT_CODE_SUFFIX = 12

        const val ID_POLICY_VIEW = "42000000-0000-0000-0000-000000000014"
        const val ID_BINDING_REQUEST = "42000000-0000-0000-0000-000000000015"
        const val ID_BINDING_APPROVE = "42000000-0000-0000-0000-000000000016"

        const val POLICY_VIEW = "regulatory_policy.view"
        const val BINDING_REQUEST = "regulatory_binding.request"
        const val BINDING_APPROVE = "regulatory_binding.approve"
        const val PACK_VIEW = "regulatory_pack.view"

        val ALL_CODES = listOf(POLICY_VIEW, BINDING_REQUEST, BINDING_APPROVE)
    }
}
