package com.finaxis.platform.regulatory.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `regulatory` module's permissions: the three `regulatory_pack.*` codes `V59` seeds (#503,
 * ADR 0060; ids `…001` to `…003`) and the two `tenant_data_key.*` codes `V61` seeds (#505, ids
 * `…005` and `…006`). Their metadata, the view each mutation implies, and the one role that holds
 * them.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPackPermissionsIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
) {
    @Test
    fun `the regulatory module holds the pack codes and the data key codes, with their metadata`() {
        val rows =
            jdbcTemplate.queryForList(
                "SELECT id::text AS id, permission_code, module_code, risk_level, status, kind, " +
                    "grant_scope FROM permission WHERE module_code = 'regulatory' ORDER BY id",
            )

        assertEquals(
            listOf(
                listOf(ID_VIEW, "regulatory_pack.view", "LOW", "VIEW"),
                listOf(ID_PROPOSE, "regulatory_pack.propose", "HIGH", "MUTATION"),
                listOf(ID_APPROVE, "regulatory_pack.approve", "HIGH", "MUTATION"),
                listOf(ID_DATA_KEY_VIEW, "tenant_data_key.view", "LOW", "VIEW"),
                listOf(ID_DATA_KEY_ROTATE, "tenant_data_key.rotate", "CRITICAL", "MUTATION"),
                listOf(ID_POLICY_VIEW, "regulatory_policy.view", "LOW", "VIEW"),
                listOf(ID_BINDING_REQUEST, "regulatory_binding.request", "HIGH", "MUTATION"),
                listOf(ID_BINDING_APPROVE, "regulatory_binding.approve", "HIGH", "MUTATION"),
            ),
            rows.map { listOf(it["id"], it["permission_code"], it["risk_level"], it["kind"]) },
        )
        assertTrue(rows.all { it["status"] == "ACTIVE" })
        // The profile view is a tenant's own read (ADR 0060 W7); the rest are platform acts.
        val scopes = rows.associate { it["permission_code"] to it["grant_scope"] }
        assertEquals("TENANT", scopes["regulatory_policy.view"])
        assertEquals(
            setOf("PLATFORM"),
            scopes.filterKeys { it != "regulatory_policy.view" }.values.toSet(),
        )
        assertEquals(
            RegulatoryPermissions.ALL + DATA_KEY_CODES + BINDING_CODES,
            rows.map { it["permission_code"] }.toSet(),
        )
        assertEquals(
            listOf(
                ID_VIEW,
                ID_PROPOSE,
                ID_APPROVE,
                ID_CONFIG_CHANGE_VIEW,
                ID_DATA_KEY_VIEW,
                ID_DATA_KEY_ROTATE,
                ID_MARKET_HOLIDAY_MANAGE,
                ID_CALENDAR_VIEW,
                ID_CALENDAR_PROPOSE,
                ID_CALENDAR_APPROVE,
                ID_AUTHORITY_VIEW,
                ID_AUTHORITY_PROPOSE,
                ID_AUTHORITY_APPROVE,
                ID_POLICY_VIEW,
                ID_BINDING_REQUEST,
                ID_BINDING_APPROVE,
            ),
            jdbcTemplate.queryForList(
                "SELECT id::text FROM permission WHERE id::text LIKE '42000000-%' ORDER BY id",
                String::class.java,
            ),
        )
    }

    @Test
    fun `each mutation requires the pack view and the view requires nothing`() {
        assertEquals(setOf("regulatory_pack.view"), requiredViews("regulatory_pack.propose"))
        assertEquals(setOf("regulatory_pack.view"), requiredViews("regulatory_pack.approve"))
        assertEquals(emptySet(), requiredViews("regulatory_pack.view"))
    }

    @Test
    fun `only the platform super admin holds a regulatory platform code`() {
        // Seeded roles only: a custom role that a test grants a code to is the caller's own
        // composition, not the seeded catalogue this test pins (#509, Task 6). The module filter
        // covers the data key and binding codes too; the profile view is a tenant's own read
        // (ADR 0060 W7), so that code is excluded from the query, not the seeded tenant
        // administrators by name.
        val holders =
            jdbcTemplate.queryForList(
                "SELECT DISTINCT rp.role_id::text FROM role_permission rp " +
                    "JOIN permission p ON p.id = rp.permission_id " +
                    "JOIN role r ON r.id = rp.role_id " +
                    "WHERE p.module_code = 'regulatory' " +
                    "AND p.permission_code <> 'regulatory_policy.view' AND r.system_role",
                String::class.java,
            )
        assertEquals(listOf(PLATFORM_SUPER_ADMIN), holders)
        assertEquals(
            8L,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                    "ON p.id = rp.permission_id " +
                    "WHERE p.module_code = 'regulatory' AND rp.role_id = ?::uuid",
                Long::class.java,
                PLATFORM_SUPER_ADMIN,
            ),
        )
        assertEquals(
            0L,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM membership_permission mp JOIN permission p " +
                    "ON p.id = mp.permission_id WHERE p.module_code = 'regulatory'",
                Long::class.java,
            ),
        )
    }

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

    private companion object {
        const val ID_VIEW = "42000000-0000-0000-0000-000000000001"
        const val ID_PROPOSE = "42000000-0000-0000-0000-000000000002"
        const val ID_APPROVE = "42000000-0000-0000-0000-000000000003"
        const val ID_CONFIG_CHANGE_VIEW = "42000000-0000-0000-0000-000000000004"
        const val ID_DATA_KEY_VIEW = "42000000-0000-0000-0000-000000000005"
        const val ID_DATA_KEY_ROTATE = "42000000-0000-0000-0000-000000000006"
        const val ID_MARKET_HOLIDAY_MANAGE = "42000000-0000-0000-0000-000000000007"
        const val ID_CALENDAR_VIEW = "42000000-0000-0000-0000-000000000008"
        const val ID_CALENDAR_PROPOSE = "42000000-0000-0000-0000-000000000009"
        const val ID_CALENDAR_APPROVE = "42000000-0000-0000-0000-000000000010"
        const val ID_AUTHORITY_VIEW = "42000000-0000-0000-0000-000000000011"
        const val ID_AUTHORITY_PROPOSE = "42000000-0000-0000-0000-000000000012"
        const val ID_AUTHORITY_APPROVE = "42000000-0000-0000-0000-000000000013"
        const val ID_POLICY_VIEW = "42000000-0000-0000-0000-000000000014"
        const val ID_BINDING_REQUEST = "42000000-0000-0000-0000-000000000015"
        const val ID_BINDING_APPROVE = "42000000-0000-0000-0000-000000000016"
        val DATA_KEY_CODES = setOf("tenant_data_key.view", "tenant_data_key.rotate")
        val BINDING_CODES =
            setOf(
                "regulatory_policy.view",
                "regulatory_binding.request",
                "regulatory_binding.approve",
            )
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
    }
}
