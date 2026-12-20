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
 * `V62`'s calendar permission section, on PostgreSQL (#507, ADR 0060 Q7, Q8, D13).
 *
 * Flyway has finished by the time a test runs, so the migration's own run granted nothing to the
 * organisations these tests create. They seed the shapes an upgraded installation holds and run the
 * permission section of the migration file itself, from its `INSERT INTO permission (` marker, as
 * the owner Flyway runs it as. The table part of `V62` is not re-runnable (`CREATE TABLE` without
 * `IF NOT EXISTS`), so it is not run here. The section is re-runnable by design (`ON CONFLICT DO
 * NOTHING`), which is what makes running it again legitimate.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BusinessCalendarPermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    /** As the owner, the role Flyway runs `V62` as. */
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
    fun `each code is seeded with its id, kind, scope, risk, module and view`() {
        runPermissionSection()

        val rows =
            jdbcTemplate.queryForList(
                "SELECT id::text AS id, permission_code, kind, grant_scope, risk_level, " +
                    "module_code, status FROM permission WHERE id::text LIKE '42000000-%' " +
                    "AND id::text >= '42000000-0000-0000-0000-000000000007' " +
                    "AND id::text <= '42000000-0000-0000-0000-000000000010' ORDER BY id",
            )
        assertEquals(
            EXPECTED_ROWS,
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

        assertEquals(
            setOf(VIEW),
            requiredViews(MARKET_HOLIDAY_MANAGE),
            "market_holiday.manage requires the business calendar view",
        )
        assertEquals(setOf(VIEW), requiredViews(PROPOSE))
        assertEquals(setOf(VIEW), requiredViews(APPROVE))
        assertEquals(emptySet(), requiredViews(VIEW), "the view requires nothing")
    }

    @Test
    fun `a seeded tenant administrator and the local administrator receive the tenant codes`() {
        val organisationId = seedOrganisation()
        val tenantAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)
        revokeFromRole(LOCAL_ADMIN_ROLE)
        revokeFromRole(tenantAdmin)
        assertFalse(holdsCode(tenantAdmin, VIEW))
        assertFalse(holdsCode(LOCAL_ADMIN_ROLE, VIEW))

        runPermissionSection()

        for (roleId in listOf(tenantAdmin, LOCAL_ADMIN_ROLE)) {
            TENANT_CODES.forEach { code ->
                assertTrue(holdsCode(roleId, code), "role $roleId is granted $code")
            }
            assertFalse(holdsCode(roleId, MARKET_HOLIDAY_MANAGE), "role $roleId is not granted")
        }
    }

    @Test
    fun `the platform super admin holds all four codes`() {
        revokeFromRole(PLATFORM_SUPER_ADMIN)
        assertFalse(holdsCode(PLATFORM_SUPER_ADMIN, VIEW))

        runPermissionSection()

        (TENANT_CODES + MARKET_HOLIDAY_MANAGE).forEach { code ->
            assertTrue(holdsCode(PLATFORM_SUPER_ADMIN, code), "the super admin holds $code")
        }
    }

    @Test
    fun `no other seeded role holds a calendar code`() {
        val organisationId = seedOrganisation()
        val customisedAdmin = seedRole(organisationId, "TENANT_ADMIN", system = false)
        val auditor = seedRole(organisationId, "TENANT_AUDITOR", system = true)
        val branchManager = seedRole(organisationId, "BRANCH_MANAGER", system = true)
        val accountingApprover = seedRole(organisationId, "ACCOUNTING_APPROVER", system = true)

        runPermissionSection()

        listOf(customisedAdmin, auditor, branchManager, accountingApprover).forEach { roleId ->
            CALENDAR_CODES.forEach { code ->
                assertFalse(holdsCode(roleId, code), "role $roleId does not hold $code")
            }
        }
        CALENDAR_CODES.forEach { code ->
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
        val calendarGrants: Long,
        val requirements: Long,
        val rolePermissions: Long,
    )

    private fun snapshot() =
        Snapshot(
            count(
                "SELECT COUNT(*) FROM permission WHERE permission_code IN " +
                    "('business_calendar.view', 'business_calendar.propose', " +
                    "'business_calendar.approve', 'market_holiday.manage')",
            ),
            count(
                "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                    "ON p.id = rp.permission_id WHERE p.permission_code IN " +
                    "('business_calendar.view', 'business_calendar.propose', " +
                    "'business_calendar.approve', 'market_holiday.manage')",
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

    /** Removes the calendar codes from a seeded role, to reproduce a role that predates them. */
    private fun revokeFromRole(roleId: Any) {
        jdbcTemplate.update(
            "DELETE FROM role_permission WHERE role_id = ?::uuid AND permission_id IN " +
                "(SELECT id FROM permission WHERE permission_code IN " +
                "('business_calendar.view', 'business_calendar.propose', " +
                "'business_calendar.approve', 'market_holiday.manage'))",
            roleId.toString(),
        )
    }

    /**
     * Runs the permission section of `V62`: from its first `INSERT INTO permission (` to the end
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
            ) VALUES (?, ?, 'V62 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V62-" + id.toString().takeLast(TENANT_CODE_SUFFIX),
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
        const val MIGRATION = "db/migration/V62__business_calendar.sql"
        const val PERMISSION_SECTION_MARKER = "INSERT INTO permission ("
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE = "77777777-7777-7777-7777-777777777777"
        const val TENANT_CODE_SUFFIX = 12

        const val MARKET_HOLIDAY_MANAGE = "market_holiday.manage"
        const val VIEW = "business_calendar.view"
        const val PROPOSE = "business_calendar.propose"
        const val APPROVE = "business_calendar.approve"

        val TENANT_CODES = listOf(VIEW, PROPOSE, APPROVE)
        val CALENDAR_CODES = TENANT_CODES + MARKET_HOLIDAY_MANAGE

        /** id, code, kind, scope, risk, module and status, as the ERD and ADR 0060 plan them. */
        val EXPECTED_ROWS =
            listOf(
                listOf(
                    "42000000-0000-0000-0000-000000000007",
                    MARKET_HOLIDAY_MANAGE,
                    "MUTATION",
                    "PLATFORM",
                    "MEDIUM",
                    "lifecycle",
                    "ACTIVE",
                ),
                listOf(
                    "42000000-0000-0000-0000-000000000008",
                    VIEW,
                    "VIEW",
                    "TENANT",
                    "LOW",
                    "lifecycle",
                    "ACTIVE",
                ),
                listOf(
                    "42000000-0000-0000-0000-000000000009",
                    PROPOSE,
                    "MUTATION",
                    "TENANT",
                    "MEDIUM",
                    "lifecycle",
                    "ACTIVE",
                ),
                listOf(
                    "42000000-0000-0000-0000-000000000010",
                    APPROVE,
                    "MUTATION",
                    "TENANT",
                    "MEDIUM",
                    "lifecycle",
                    "ACTIVE",
                ),
            )
    }
}
