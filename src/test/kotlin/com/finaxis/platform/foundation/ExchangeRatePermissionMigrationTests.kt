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
 * `V53`'s five exchange-rate permissions and their grants, on PostgreSQL (#444, ADR 0054
 * decision 8).
 *
 * Flyway has finished by the time a test runs, so the migration's own run granted nothing to the
 * tenants these tests create. They seed the shape an upgraded installation holds (a seeded
 * `TENANT_ADMIN`, the seeded accounting maker and checker, a custom role, all predating the codes)
 * and execute the migration's permission section against it as the owner, read from the classpath
 * so a change to the file is a change to the test. Only the section from the permission inserts
 * onward runs: the tables above it are created once (`CREATE TABLE` without `IF NOT EXISTS`, on
 * purpose), and everything from the inserts on is re-runnable, which is what makes running it
 * again legitimate. The tables, constraints and column grants are
 * [com.finaxis.platform.accounting.schema.ExchangeRateSchemaIntegrationTests]'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ExchangeRatePermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    /** As the owner, the role Flyway runs `V53` as. */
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
    fun `the five codes exist once, in the accounting block, each mutation needing the view`() {
        runPermissionSection()

        val rows =
            jdbcTemplate
                .queryForList(
                    """
                    SELECT permission_code, id::text AS id, module_code, risk_level, status, kind,
                           grant_scope, system_permission
                    FROM permission WHERE permission_code LIKE 'exchange\_rate%'
                    ORDER BY id
                    """.trimIndent(),
                ).associateBy { it["permission_code"] as String }

        assertEquals(EXPECTED_CODES.keys, rows.keys)
        EXPECTED_CODES.forEach { (code, expected) ->
            val row = rows.getValue(code)
            assertEquals(expected.id, row["id"], code)
            assertEquals(expected.risk, row["risk_level"], code)
            assertEquals(expected.kind, row["kind"], code)
            assertEquals("accounting", row["module_code"], code)
            assertEquals("ACTIVE", row["status"], code)
            assertEquals("TENANT", row["grant_scope"], code)
            assertEquals(true, row["system_permission"], code)
        }
        assertEquals(
            EXPECTED_CODES.filterValues { it.kind == "MUTATION" }.keys.associateWith {
                setOf("exchange_rate.view")
            },
            requirements(),
        )
    }

    @Test
    fun `every tenant administrator, the local one and the platform admin hold all five`() {
        val organisationId = seedOrganisation()
        val legacyAdmin = seedRole(organisationId, "TENANT_ADMIN", system = true)

        runPermissionSection()

        assertEquals(EXPECTED_CODES.keys, codesOf(legacyAdmin))
        assertEquals(EXPECTED_CODES.keys, codesOf(LOCAL_ADMIN_ROLE).filterExchangeRate())
        assertEquals(EXPECTED_CODES.keys, codesOf(PLATFORM_SUPER_ADMIN).filterExchangeRate())
    }

    @Test
    fun `the maker proposes, the checker approves, and no other role holds a code`() {
        val organisationId = seedOrganisation()
        val operator =
            seedRole(organisationId, "ACCOUNTING_OPERATOR", system = true, "journal.view")
        val approver =
            seedRole(organisationId, "ACCOUNTING_APPROVER", system = true, "journal.view")
        val custom = seedRole(organisationId, "CUSTOM_MAKER", system = false, "journal.view")
        val lookalikeAdmin = seedRole(seedOrganisation(), "TENANT_ADMIN", system = false)
        val foreignLocalAdmin = seedRole(organisationId, "local-admin", system = true)

        runPermissionSection()

        assertEquals(
            setOf("journal.view", "exchange_rate.view", "exchange_rate.propose"),
            codesOf(operator),
        )
        assertEquals(
            setOf("journal.view", "exchange_rate.view", "exchange_rate.approve"),
            codesOf(approver),
        )
        assertEquals(setOf("journal.view"), codesOf(custom))
        assertEquals(emptySet(), codesOf(lookalikeAdmin))
        assertEquals(emptySet(), codesOf(foreignLocalAdmin))
        assertEquals(emptySet(), codesOf(PLATFORM_SUPPORT).filterExchangeRate())
        assertEquals(
            emptyList(),
            jdbcTemplate.queryForList(
                """
                SELECT r.role_code || ' in ' || r.organisation_id FROM role_permission rp
                JOIN role r ON r.id = rp.role_id
                JOIN permission p ON p.id = rp.permission_id
                WHERE p.permission_code LIKE 'exchange\_rate\_tolerance%'
                  AND r.system_role
                  AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN')
                """.trimIndent(),
                String::class.java,
            ),
            "no seeded role but the administrators' holds a tolerance code",
        )
        assertEquals(
            0L,
            count(
                """
                SELECT COUNT(*) FROM membership_permission mp
                JOIN permission p ON p.id = mp.permission_id
                WHERE p.permission_code LIKE 'exchange\_rate%'
                  AND mp.organisation_id = '$organisationId'
                """.trimIndent(),
            ),
            "no direct override is created in the seeded organisation",
        )
    }

    @Test
    fun `re-running the permission section changes nothing`() {
        val organisationId = seedOrganisation()
        seedRole(organisationId, "TENANT_ADMIN", system = true)
        seedRole(organisationId, "ACCOUNTING_OPERATOR", system = true)
        runPermissionSection()
        val afterFirst = snapshot()

        runPermissionSection()
        runPermissionSection()

        assertEquals(afterFirst, snapshot())
    }

    private data class Expected(
        val id: String,
        val kind: String,
        val risk: String,
    )

    private data class Snapshot(
        val permissions: Long,
        val rolePermissions: Long,
        val requirements: Long,
    )

    private fun snapshot() =
        Snapshot(
            count("SELECT COUNT(*) FROM permission WHERE permission_code LIKE 'exchange\\_rate%'"),
            count("SELECT COUNT(*) FROM role_permission"),
            count("SELECT COUNT(*) FROM permission_view_requirement"),
        )

    private fun count(sql: String): Long = jdbcTemplate.queryForObject(sql, Long::class.java)!!

    /** The migration from its permission inserts onward, with its role placeholder resolved. */
    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val section = file.substring(file.indexOf("INSERT INTO permission ("))
        jdbcTemplate.execute(section.replace("\${app-role}", APPLICATION_ROLE))
    }

    private fun requirements(): Map<String, Set<String>> =
        jdbcTemplate
            .queryForList(
                """
                SELECT m.permission_code AS mutation, v.permission_code AS view
                FROM permission_view_requirement r
                JOIN permission m ON m.id = r.permission_id
                JOIN permission v ON v.id = r.required_view_permission_id
                WHERE m.permission_code LIKE 'exchange\_rate%'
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
            ) VALUES (?, ?, 'V53 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V53-" + id.toString().takeLast(TENANT_CODE_SUFFIX),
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

    private fun Set<String>.filterExchangeRate(): Set<String> =
        filter { it.startsWith("exchange_rate") }.toSet()

    private companion object {
        const val MIGRATION = "db/migration/V53__accounting_exchange_rates_and_tolerance.sql"
        const val APPLICATION_ROLE = "finaxis_app"
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE = "77777777-7777-7777-7777-777777777777"
        const val TENANT_CODE_SUFFIX = 12

        val EXPECTED_CODES =
            mapOf(
                "exchange_rate.view" to
                    Expected("41000000-0000-0000-0000-000000000029", "VIEW", "LOW"),
                "exchange_rate.propose" to
                    Expected("41000000-0000-0000-0000-000000000030", "MUTATION", "MEDIUM"),
                "exchange_rate.approve" to
                    Expected("41000000-0000-0000-0000-000000000031", "MUTATION", "HIGH"),
                "exchange_rate_tolerance.propose" to
                    Expected("41000000-0000-0000-0000-000000000032", "MUTATION", "HIGH"),
                "exchange_rate_tolerance.approve" to
                    Expected("41000000-0000-0000-0000-000000000033", "MUTATION", "HIGH"),
            )
    }
}
