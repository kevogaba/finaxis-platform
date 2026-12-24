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
 * Re-runs `V86`'s permission section, from its first `INSERT INTO permission (` to its
 * post-conditions, over the organisations an upgraded installation would hold. The table part is
 * not re-runnable and is not run, and neither are the post-conditions, which count the codes as
 * they stood at `V86`. Flyway ran them when the database was migrated.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MemberPrivacyPermissionMigrationTests(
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
    fun `administrators receive the four codes and no other seeded role does`() {
        val organisationId = seedOrganisation()
        val tenantAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)
        val customised = seedRole(organisationId, "TENANT_ADMIN_COPY", system = false)
        val auditor = seedRole(organisationId, "TENANT_AUDITOR", system = true)
        val administrators = listOf(tenantAdmin, LOCAL_ADMIN_ROLE, PLATFORM_SUPER_ADMIN)
        administrators.forEach(::revoke)
        administrators.forEach { role -> assertFalse(holds(role, "data_subject_request.view")) }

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
        jdbcTemplate.update(
            "DELETE FROM role_permission WHERE role_id = ?::uuid AND permission_id IN " +
                "(SELECT id FROM permission WHERE permission_code IN " +
                "('member_consent.record', 'data_subject_request.view', " +
                "'data_subject_request.manage', 'data_subject_request.approve'))",
            roleId,
        )
    }

    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val start = file.indexOf(MARKER)
        assertTrue(start > 0, "the permission section marker exists in $MIGRATION")
        assertEquals(start, file.lastIndexOf(MARKER), "the marker occurs once")
        val end = file.indexOf(POST_CONDITIONS)
        assertTrue(end > start, "the post-conditions follow the grants in $MIGRATION")
        jdbcTemplate.execute(file.substring(start, end))
    }

    private fun seedOrganisation(): UUID {
        val id = uuidV7()
        jdbcTemplate.update(
            """
            INSERT INTO organisation (
                id, tenant_code, display_name, country_code, base_currency_code, timezone,
                status, activated_at, created_at, updated_at
            ) VALUES (?, ?, 'V86 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V86-" + id.toString().takeLast(12),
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
        const val MIGRATION = "db/migration/V86__member_consent_and_data_subject_requests.sql"
        const val MARKER = "INSERT INTO permission ("
        const val POST_CONDITIONS = "-- Post-conditions (the permission section)"
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE = "77777777-7777-7777-7777-777777777777"
        val CODES =
            listOf(
                "member_consent.record",
                "data_subject_request.view",
                "data_subject_request.manage",
                "data_subject_request.approve",
            )
    }
}
