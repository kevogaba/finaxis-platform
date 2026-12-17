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
 * `V60`'s `config_change.view` permission section, on PostgreSQL (#504, ADR 0060 D9).
 *
 * Flyway has finished by the time a test runs, so the migration's own run granted nothing to the
 * organisations these tests create. They seed the shapes an upgraded installation holds and run the
 * permission section of the migration file itself, from its `INSERT INTO permission (` marker, as
 * the owner Flyway runs it as. The table part of `V60` is not re-runnable (`CREATE TABLE` without
 * `IF NOT EXISTS`), so it is not run here. The section is re-runnable by design (`ON CONFLICT DO
 * NOTHING`), which is what makes running it again legitimate.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ConfigChangePermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    /** As the owner, the role Flyway runs `V60` as. */
    private val jdbcTemplate: JdbcTemplate = database.ownerJdbcTemplate

    private val organisations = mutableListOf<UUID>()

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
    fun `a seeded tenant administrator and the local administrator receive the code on upgrade`() {
        val organisationId = seedOrganisation()
        val tenantAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)
        revokeFromRole(LOCAL_ADMIN_ROLE)
        assertFalse(holdsCode(tenantAdmin))
        assertFalse(holdsCode(LOCAL_ADMIN_ROLE))

        runPermissionSection()

        assertTrue(holdsCode(tenantAdmin), "the seeded tenant administrator is granted")
        assertTrue(holdsCode(LOCAL_ADMIN_ROLE), "the bootstrap local administrator is granted")
    }

    @Test
    fun `a customised tenant admin, the auditor and platform support do not receive the code`() {
        val organisationId = seedOrganisation()
        val customised = seedRole(organisationId, "TENANT_ADMIN", system = false)
        val auditor = seedRole(organisationId, "TENANT_AUDITOR", system = true)

        runPermissionSection()

        assertFalse(holdsCode(customised), "a tenant-customised TENANT_ADMIN is not granted")
        assertFalse(holdsCode(auditor), "TENANT_AUDITOR does not hold the code")
        assertFalse(holdsCode(PLATFORM_SUPPORT), "PLATFORM_SUPPORT does not hold the code")
    }

    @Test
    fun `the platform super admin holds the code`() {
        revokeFromRole(PLATFORM_SUPER_ADMIN)
        assertFalse(holdsCode(PLATFORM_SUPER_ADMIN))

        runPermissionSection()

        assertTrue(holdsCode(PLATFORM_SUPER_ADMIN))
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
        val configGrants: Long,
        val rolePermissions: Long,
    )

    private fun snapshot() =
        Snapshot(
            count(
                "SELECT COUNT(*) FROM permission WHERE permission_code = 'config_change.view'",
            ),
            count(
                "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                    "ON p.id = rp.permission_id WHERE p.permission_code = 'config_change.view'",
            ),
            count("SELECT COUNT(*) FROM role_permission"),
        )

    private fun count(sql: String): Long = jdbcTemplate.queryForObject(sql, Long::class.java)!!

    /** Whether the role [roleId] (a UUID or its text) holds `config_change.view`. */
    private fun holdsCode(roleId: Any): Boolean =
        count(
            "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                "ON p.id = rp.permission_id WHERE p.permission_code = 'config_change.view' " +
                "AND rp.role_id = '$roleId'::uuid",
        ) > 0L

    /** Removes the code from a seeded role, to reproduce a role that predates it. */
    private fun revokeFromRole(roleId: String) {
        jdbcTemplate.update(
            "DELETE FROM role_permission WHERE role_id = ?::uuid AND permission_id IN " +
                "(SELECT id FROM permission WHERE permission_code = 'config_change.view')",
            roleId,
        )
    }

    /**
     * Runs the permission section of `V60`: from its first `INSERT INTO permission (` to the end
     * of the file. The table part above it is not re-runnable and is not run.
     */
    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val start = file.indexOf(PERMISSION_SECTION_MARKER)
        assertTrue(start > 0, "the permission section marker exists in $MIGRATION")
        jdbcTemplate.execute(file.substring(start))
    }

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, activated_at, created_at, updated_at
            ) VALUES (?, ?, 'V60 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V60-" + id.toString().takeLast(TENANT_CODE_SUFFIX),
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
        const val MIGRATION = "db/migration/V60__configuration_change_log.sql"
        const val PERMISSION_SECTION_MARKER = "INSERT INTO permission ("
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE = "77777777-7777-7777-7777-777777777777"
        const val TENANT_CODE_SUFFIX = 12
    }
}
