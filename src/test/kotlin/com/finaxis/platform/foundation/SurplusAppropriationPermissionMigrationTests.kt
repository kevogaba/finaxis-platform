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
import kotlin.test.assertTrue

/**
 * `V74`'s three `appropriation.*` permissions, their view requirements and their grants, read from
 * the migrated database (#524, ADR 0061 D11). The migration is not re-runnable, so only its grant
 * section is run again, over roles seeded here.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SurplusAppropriationPermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    /** The application's own connection, which reads what the migration granted. */
    private val jdbcTemplate: JdbcTemplate = database.ownerJdbcTemplate

    @Test
    fun `the three codes are accounting tenant permissions at their identifiers and risks`() {
        val rows =
            jdbcTemplate.queryForList(
                """
                SELECT id::text AS id, permission_code, module_code, risk_level, status, kind,
                       grant_scope
                FROM permission WHERE permission_code LIKE 'appropriation.%'
                ORDER BY id
                """.trimIndent(),
            )
        val actual = rows.map { row -> row.mapValues { it.value.toString() } }
        assertEquals(
            listOf(
                row("41000000-0000-0000-0000-000000000048", VIEW, "LOW", "VIEW"),
                row("41000000-0000-0000-0000-000000000049", PREPARE, "MEDIUM", "MUTATION"),
                row("41000000-0000-0000-0000-000000000050", APPROVE, "HIGH", "MUTATION"),
            ),
            actual,
        )
    }

    @Test
    fun `preparing needs the view and the chart, approving the view and the journals`() {
        assertEquals(emptySet(), requiredViewsOf(VIEW))
        assertEquals(setOf(VIEW, "gl_account.view"), requiredViewsOf(PREPARE))
        assertEquals(setOf(VIEW, "journal.view"), requiredViewsOf(APPROVE))
    }

    @Test
    fun `the platform administrator and the local administrator hold all three`() {
        val localAdmin =
            jdbcTemplate.queryForObject(
                """
                SELECT id::text FROM role
                WHERE organisation_id = '22222222-2222-2222-2222-222222222222'
                  AND role_code = 'local-admin'
                """.trimIndent(),
                String::class.java,
            )!!
        assertTrue(CODES.all { it in codesOf(PLATFORM_SUPER_ADMIN) })
        assertTrue(CODES.all { it in codesOf(localAdmin) })
    }

    @Test
    fun `administrators hold all, the operator prepares, the approver approves`() {
        val organisationId = seedOrganisation()
        val admin = seedRole(organisationId, "TENANT_ADMIN", system = true)
        val operator = seedRole(organisationId, "ACCOUNTING_OPERATOR", system = true)
        val approver = seedRole(organisationId, "ACCOUNTING_APPROVER", system = true)
        val custom = seedRole(organisationId, "CUSTOM_ADMIN", system = false)

        runPermissionSection()

        assertEquals(CODES, codesOf(admin.toString()).intersect(CODES))
        assertEquals(setOf(VIEW, PREPARE), codesOf(operator.toString()).intersect(CODES))
        assertEquals(setOf(VIEW, APPROVE), codesOf(approver.toString()).intersect(CODES))
        assertEquals(emptySet(), codesOf(custom.toString()).intersect(CODES))
    }

    private fun row(
        id: String,
        code: String,
        risk: String,
        kind: String,
    ): Map<String, String> =
        mapOf(
            "id" to id,
            "permission_code" to code,
            "module_code" to "accounting",
            "risk_level" to risk,
            "status" to "ACTIVE",
            "kind" to kind,
            "grant_scope" to "TENANT",
        )

    private fun requiredViewsOf(code: String): Set<String> =
        jdbcTemplate
            .queryForList(
                """
                SELECT v.permission_code AS view_code
                FROM permission_view_requirement r
                JOIN permission m ON m.id = r.permission_id
                JOIN permission v ON v.id = r.required_view_permission_id
                WHERE m.permission_code = ?
                """.trimIndent(),
                code,
            ).map { it["view_code"] as String }
            .toSet()

    private fun codesOf(roleId: String): Set<String> =
        jdbcTemplate
            .queryForList(
                """
                SELECT p.permission_code AS code
                FROM role_permission rp JOIN permission p ON p.id = rp.permission_id
                WHERE rp.role_id = ?::uuid
                """.trimIndent(),
                roleId,
            ).map { it["code"] as String }
            .toSet()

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

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, activated_at, created_at, updated_at
            ) VALUES (?, ?, 'V74 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V74-" + id.toString().takeLast(TENANT_CODE_SUFFIX),
        )
        organisations += id
        return id
    }

    private fun seedRole(
        organisationId: UUID,
        roleCode: String,
        system: Boolean,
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
        return roleId
    }

    /** Re-runs V74's grant section, idempotent by construction (ON CONFLICT DO NOTHING). */
    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val section =
            file.substring(
                file.indexOf("-- 3. Permissions"),
                file.indexOf("-- 4. The APPROPRIATION entry type"),
            )
        jdbcTemplate.execute(section)
    }

    private companion object {
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val MIGRATION = "db/migration/V74__accounting_surplus_appropriation.sql"
        const val TENANT_CODE_SUFFIX = 12
        const val VIEW = "appropriation.view"
        const val PREPARE = "appropriation.prepare"
        const val APPROVE = "appropriation.approve"
        val CODES = setOf(VIEW, PREPARE, APPROVE)
    }
}
