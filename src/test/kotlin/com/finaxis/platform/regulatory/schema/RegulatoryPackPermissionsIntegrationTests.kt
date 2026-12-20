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
 * The three `regulatory_pack.*` permissions `V59` seeds (#503, ADR 0060; ERD "Permissions: the
 * `42000000-…` block", ids `…001` to `…003`): their metadata, the view each mutation implies, and
 * the one role that holds them.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPackPermissionsIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
) {
    @Test
    fun `the three codes are the regulatory module's, with their exact metadata`() {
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
            ),
            rows.map { listOf(it["id"], it["permission_code"], it["risk_level"], it["kind"]) },
        )
        assertTrue(rows.all { it["status"] == "ACTIVE" && it["grant_scope"] == "PLATFORM" })
        assertEquals(
            RegulatoryPermissions.ALL,
            rows.map { it["permission_code"] }.toSet(),
        )
        assertEquals(
            listOf(ID_VIEW, ID_PROPOSE, ID_APPROVE, ID_CONFIG_CHANGE_VIEW),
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
    fun `only the platform super admin holds a regulatory pack code`() {
        val holders =
            jdbcTemplate.queryForList(
                "SELECT DISTINCT rp.role_id::text FROM role_permission rp " +
                    "JOIN permission p ON p.id = rp.permission_id " +
                    "WHERE p.module_code = 'regulatory'",
                String::class.java,
            )
        assertEquals(listOf(PLATFORM_SUPER_ADMIN), holders)
        assertEquals(
            3L,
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
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
    }
}
