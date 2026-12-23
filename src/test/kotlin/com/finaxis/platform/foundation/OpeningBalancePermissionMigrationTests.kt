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
 * `V71`'s four `opening_balance.*` permissions, their view requirements and their grants, and the
 * `OPENING` entry type, read from the migrated database (#520, ADR 0061 D4, W3, B4).
 *
 * Unlike `StrandedDraftCancelPermissionMigrationTests`, this runs no migration: `V71` is not
 * re-runnable (its pre-conditions refuse a second run), and Flyway has already applied it to the
 * context's database. The state it left is what the test pins.
 *
 * The rules pinned: `opening_balance.reverse` is a break-glass code held by the administrators
 * only; `opening_balance.approve` is held by the seeded approver and the administrators; the
 * operator holds the view and `prepare` and nothing that approves or reverses; the entry type CHECK
 * admits `OPENING` and is validated.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OpeningBalancePermissionMigrationTests(
    database: IsolatedPostgresDatabase,
) {
    /** The application's own connection, which reads what the migration granted. */
    private val jdbcTemplate: JdbcTemplate = database.ownerJdbcTemplate

    @Test
    fun `the four codes are accounting tenant codes at their identifiers, kinds and risks`() {
        val rows =
            jdbcTemplate.queryForList(
                """
                SELECT id::text AS id, permission_code, module_code, risk_level, status, kind,
                       grant_scope
                FROM permission WHERE permission_code LIKE 'opening_balance.%'
                ORDER BY permission_code
                """.trimIndent(),
            )
        val actual = rows.map { row -> row.mapValues { it.value.toString() } }
        assertEquals(
            listOf(
                row(
                    "41000000-0000-0000-0000-000000000045",
                    "opening_balance.view",
                    "LOW",
                    "VIEW",
                ),
                row(
                    "41000000-0000-0000-0000-000000000043",
                    "opening_balance.prepare",
                    "MEDIUM",
                    "MUTATION",
                ),
                row(
                    "41000000-0000-0000-0000-000000000042",
                    "opening_balance.approve",
                    "HIGH",
                    "MUTATION",
                ),
                row(
                    "41000000-0000-0000-0000-000000000044",
                    "opening_balance.reverse",
                    "HIGH",
                    "MUTATION",
                ),
            ).sortedBy { it["permission_code"] },
            actual,
        )
    }

    @Test
    fun `each mutation requires the views the plan names, and the view requires none`() {
        assertEquals(
            setOf("opening_balance.view", "gl_account.view"),
            requiredViewsOf("opening_balance.prepare"),
        )
        assertEquals(
            setOf("opening_balance.view", "journal.view"),
            requiredViewsOf("opening_balance.approve"),
        )
        assertEquals(
            setOf("opening_balance.view", "journal.view"),
            requiredViewsOf("opening_balance.reverse"),
        )
        assertEquals(emptySet(), requiredViewsOf("opening_balance.view"))
    }

    @Test
    fun `the platform administrator and the local administrator hold all four`() {
        val localAdmin =
            jdbcTemplate.queryForObject(
                """
                SELECT id::text FROM role
                WHERE organisation_id = '22222222-2222-2222-2222-222222222222'
                  AND role_code = 'local-admin'
                """.trimIndent(),
                String::class.java,
            )!!
        assertTrue(OPENING_CODES.all { it in codesOf(PLATFORM_SUPER_ADMIN) })
        assertTrue(OPENING_CODES.all { it in codesOf(localAdmin) })
    }

    @Test
    fun `the operator holds the view and prepare, and the approver the view and approve`() {
        val organisationId = seedOrganisation()
        val operator = seedRole(organisationId, "ACCOUNTING_OPERATOR", system = true)
        val approver = seedRole(organisationId, "ACCOUNTING_APPROVER", system = true)

        runPermissionSection()

        assertEquals(
            setOf("opening_balance.view", "opening_balance.prepare"),
            codesOf(operator.toString()).intersect(OPENING_CODES),
        )
        assertEquals(
            setOf("opening_balance.view", "opening_balance.approve"),
            codesOf(approver.toString()).intersect(OPENING_CODES),
        )
    }

    @Test
    fun `no other seeded role holds an opening code, and reversal is administrators only`() {
        val holders =
            jdbcTemplate
                .queryForList(
                    """
                    SELECT p.permission_code AS code, r.role_code AS role
                    FROM role_permission rp
                    JOIN role r ON r.id = rp.role_id AND r.organisation_id = rp.organisation_id
                    JOIN permission p ON p.id = rp.permission_id
                    WHERE p.permission_code LIKE 'opening_balance.%' AND r.system_role
                    """.trimIndent(),
                ).map { it["code"] as String to it["role"] as String }
                .toSet()

        val roles = holders.map { it.second }.toSet()
        assertTrue(roles.all { it in ALLOWED_ROLES }, "roles holding an opening code: $roles")
        val reversers = holders.filter { it.first == "opening_balance.reverse" }.map { it.second }
        assertTrue(
            reversers.isNotEmpty() && reversers.all { it in ADMINISTRATOR_ROLES },
            "$reversers",
        )
    }

    @Test
    fun `the entry type CHECK admits OPENING beside the five others, and is validated`() {
        val definition =
            jdbcTemplate.queryForObject(
                """
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                WHERE conrelid = 'public.journal_entry'::regclass
                  AND conname = 'chk_journal_entry_type'
                """.trimIndent(),
                String::class.java,
            )!!
        val types = listOf("STANDARD", "MANUAL", "REVERSAL", "REVALUATION", "CLOSING", "OPENING")
        for (type in types) {
            assertTrue("'$type'" in definition, "$type is admitted: $definition")
        }
        val validated =
            jdbcTemplate.queryForObject(
                """
                SELECT convalidated FROM pg_constraint
                WHERE conrelid = 'public.journal_entry'::regclass
                  AND conname = 'chk_journal_entry_type'
                """.trimIndent(),
                Boolean::class.java,
            )
        assertTrue(validated == true, "chk_journal_entry_type is validated")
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
        ).toSortedMap()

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
            ) VALUES (?, ?, 'V71 Test', 'KE', 'KES', 'UTC', 'ACTIVE', NOW(), NOW(), NOW())
            """.trimIndent(),
            id,
            "V71-" + id.toString().takeLast(TENANT_CODE_SUFFIX),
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

    /**
     * Re-runs the grant and permission sections of V71 (from the permission inserts up to the
     * entry-type rebuild, which is not re-run), so each test seeds the roles it needs first, as the
     * sibling permission tests do. Idempotent by construction (ON CONFLICT DO NOTHING).
     */
    private fun runPermissionSection() {
        val file =
            ClassPathResource(MIGRATION).inputStream.use { it.readAllBytes().decodeToString() }
        val section =
            file.substring(
                file.indexOf("-- 3. Grants"),
                file.indexOf("-- 5. The OPENING entry type"),
            )
        jdbcTemplate.execute(section.replace("\${app-role}", APPLICATION_ROLE))
    }

    private companion object {
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
        const val MIGRATION = "db/migration/V71__accounting_opening_balances.sql"
        const val APPLICATION_ROLE = "finaxis_app"
        const val TENANT_CODE_SUFFIX = 12

        val OPENING_CODES =
            setOf(
                "opening_balance.view",
                "opening_balance.prepare",
                "opening_balance.approve",
                "opening_balance.reverse",
            )
        val ADMINISTRATOR_ROLES =
            setOf("TENANT_ADMIN", "local-admin", "PLATFORM_SUPER_ADMIN")
        val ALLOWED_ROLES =
            ADMINISTRATOR_ROLES + setOf("ACCOUNTING_OPERATOR", "ACCOUNTING_APPROVER")
    }
}
