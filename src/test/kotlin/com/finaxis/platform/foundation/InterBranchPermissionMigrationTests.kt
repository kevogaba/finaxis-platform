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

/**
 * `V70`'s `journal.post_inter_branch` permission and its grants, on PostgreSQL (#519, ADR 0061 B2).
 *
 * Flyway has finished by the time a test runs, so the migration's own run granted nothing to the
 * tenants these tests create. They seed the shape an upgraded installation holds (a seeded
 * `TENANT_ADMIN`, the seeded accounting maker and checker, a custom role, all predating the code)
 * and execute the migration's permission section against it as the owner, read from the classpath
 * so a change to the file is a change to the test. The section is re-runnable, which is what makes
 * running it again legitimate. The designation and the key are
 * [com.finaxis.platform.accounting.schema.InterBranchSchemaIntegrationTests]'s.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class InterBranchPermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    /** As the owner, the role Flyway runs `V70` as. */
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
    fun `the code is a medium mutation in the accounting block that needs journal view`() {
        runPermissionSection()

        val row =
            jdbcTemplate.queryForMap(
                """
                SELECT id::text AS id, module_code, risk_level, status, kind, grant_scope
                FROM permission WHERE permission_code = 'journal.post_inter_branch'
                """.trimIndent(),
            )
        assertEquals(EXPECTED_ID, row["id"])
        assertEquals("accounting", row["module_code"])
        assertEquals("MEDIUM", row["risk_level"])
        assertEquals("ACTIVE", row["status"])
        assertEquals("MUTATION", row["kind"])
        assertEquals("TENANT", row["grant_scope"])
        assertEquals(mapOf(CODE to setOf("journal.view")), requirements())
        assertEquals(1L, count("SELECT COUNT(*) FROM permission WHERE id = '$EXPECTED_ID'"))
    }

    @Test
    fun `every tenant administrator, the local one and the platform admin hold it`() {
        val organisationId = seedOrganisation()
        val legacyAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)

        runPermissionSection()

        assertEquals(setOf(CODE), codesOf(legacyAdmin).filterInterBranch())
        assertEquals(setOf(CODE), codesOf(LOCAL_ADMIN_ROLE).filterInterBranch())
        assertEquals(setOf(CODE), codesOf(PLATFORM_SUPER_ADMIN).filterInterBranch())
    }

    @Test
    fun `no operator, approver, custom or lookalike role holds it`() {
        val organisationId = seedOrganisation()
        val operator =
            seedRole(organisationId, "ACCOUNTING_OPERATOR", system = true, "journal.view")
        val approver =
            seedRole(organisationId, "ACCOUNTING_APPROVER", system = true, "journal.view")
        val custom = seedRole(organisationId, "CUSTOM_POSTER", system = false, "journal.view")
        val lookalikeAdmin = seedRole(seedOrganisation(), "TENANT_ADMIN", system = false)

        runPermissionSection()

        assertEquals(emptySet(), codesOf(operator).filterInterBranch())
        assertEquals(emptySet(), codesOf(approver).filterInterBranch())
        assertEquals(emptySet(), codesOf(custom).filterInterBranch())
        assertEquals(emptySet(), codesOf(lookalikeAdmin).filterInterBranch())
        assertEquals(emptySet(), codesOf(PLATFORM_SUPPORT).filterInterBranch())
    }

    @Test
    fun `re-running the permission section changes nothing`() {
        val organisationId = seedOrganisation()
        seedRole(organisationId, "TENANT_ADMIN", system = true)
        runPermissionSection()
        val afterFirst = snapshot()

        runPermissionSection()
        runPermissionSection()

        assertEquals(afterFirst, snapshot())
    }

    private data class Snapshot(
        val permissions: Long,
        val rolePermissions: Long,
        val requirements: Long,
    )

    private fun snapshot() =
        Snapshot(
            count("SELECT COUNT(*) FROM permission WHERE permission_code = '$CODE'"),
            count("SELECT COUNT(*) FROM role_permission"),
            count("SELECT COUNT(*) FROM permission_view_requirement"),
        )

    private fun count(sql: String): Long = jdbcTemplate.queryForObject(sql, Long::class.java)!!

    /** The migration's permission section, from its block to the key it precedes. */
    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val start = file.indexOf("-- 3. The permission")
        val end = file.indexOf("-- 4. The replacement key")
        check(start >= 0 && end > start) { "V70's permission section is not where it was" }
        jdbcTemplate.execute(file.substring(start, end))
    }

    private fun requirements(): Map<String, Set<String>> =
        jdbcTemplate
            .queryForList(
                """
                SELECT m.permission_code AS mutation, v.permission_code AS view
                FROM permission_view_requirement r
                JOIN permission m ON m.id = r.permission_id
                JOIN permission v ON v.id = r.required_view_permission_id
                WHERE m.permission_code = '$CODE'
                """.trimIndent(),
            ).groupBy({ it["mutation"] as String }, { it["view"] as String })
            .mapValues { it.value.toSet() }

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, activated_at, created_at, updated_at
            ) VALUES (?, ?, 'V70 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V70-" + id.toString().takeLast(TENANT_CODE_SUFFIX),
        )
        organisations += id
        return id
    }

    private fun seedRole(
        organisationId: UUID,
        roleCode: String,
        system: Boolean,
        vararg permissionCodes: String,
    ): UUID {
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
        permissionCodes.forEach { code ->
            jdbcTemplate.update(
                """
                INSERT INTO role_permission (
                    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
                )
                SELECT ?, ?, id, NOW(), NOW(), NOW() FROM permission WHERE permission_code = ?
                """.trimIndent(),
                organisationId,
                roleId,
                code,
            )
        }
        return roleId
    }

    private fun codesOf(roleId: Any): Set<String> =
        jdbcTemplate
            .queryForList(
                """
                SELECT p.permission_code FROM role_permission rp
                JOIN permission p ON p.id = rp.permission_id WHERE rp.role_id = ?::uuid
                """.trimIndent(),
                String::class.java,
                roleId.toString(),
            ).filterNotNull()
            .toSet()

    private fun Set<String>.filterInterBranch(): Set<String> = filter { it == CODE }.toSet()

    private companion object {
        const val MIGRATION = "db/migration/V70__accounting_inter_branch_journals.sql"
        const val CODE = "journal.post_inter_branch"
        const val EXPECTED_ID = "41000000-0000-0000-0000-000000000041"
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE = "77777777-7777-7777-7777-777777777777"
        const val TENANT_CODE_SUFFIX = 12
    }
}
