package com.finaxis.platform.common.datakeys

import com.finaxis.platform.PostgresTestConfiguration
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals

/**
 * The two data key permissions `V61` seeds (#505, ADR 0060 Q9; ERD "Permissions: the
 * `42000000-...` block", ids `...005` and `...006`): their metadata, the view the mutation needs,
 * and the roles that hold them, which is `PLATFORM_SUPER_ADMIN` alone.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantDataKeyPermissionIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
) {
    @Test
    fun `the data key permissions are platform codes of the regulatory module`() {
        assertEquals(
            mapOf(
                "id" to "42000000-0000-0000-0000-000000000005",
                "module_code" to "regulatory",
                "risk_level" to "LOW",
                "status" to "ACTIVE",
                "kind" to "VIEW",
                "grant_scope" to "PLATFORM",
            ),
            permissionRow(VIEW),
        )
        assertEquals(
            mapOf(
                "id" to "42000000-0000-0000-0000-000000000006",
                "module_code" to "regulatory",
                "risk_level" to "CRITICAL",
                "status" to "ACTIVE",
                "kind" to "MUTATION",
                "grant_scope" to "PLATFORM",
            ),
            permissionRow(ROTATE),
        )
    }

    @Test
    fun `rotation requires exactly the view and the view requires nothing`() {
        assertEquals(
            listOf(VIEW),
            jdbcTemplate.queryForList(
                "SELECT v.permission_code FROM permission_view_requirement r " +
                    "JOIN permission m ON m.id = r.permission_id " +
                    "JOIN permission v ON v.id = r.required_view_permission_id " +
                    "WHERE m.permission_code = ?",
                String::class.java,
                ROTATE,
            ),
        )
        assertEquals(
            0L,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM permission_view_requirement r JOIN permission p " +
                    "ON p.id = r.permission_id WHERE p.permission_code = ?",
                Long::class.java,
                VIEW,
            ),
        )
    }

    @Test
    fun `only the platform super administrator holds them`() {
        for (code in listOf(VIEW, ROTATE)) {
            val holders =
                jdbcTemplate
                    .queryForList(
                        "SELECT DISTINCT r.role_code FROM role_permission rp " +
                            "JOIN role r ON r.id = rp.role_id " +
                            "JOIN permission p ON p.id = rp.permission_id " +
                            "WHERE p.permission_code = ? AND r.system_role",
                        String::class.java,
                        code,
                    ).toSet()
            assertEquals(setOf("PLATFORM_SUPER_ADMIN"), holders, code)
        }
    }

    private fun permissionRow(code: String): Map<String, Any?> =
        jdbcTemplate.queryForMap(
            "SELECT id::text AS id, module_code, risk_level, status, kind, grant_scope " +
                "FROM permission WHERE permission_code = ?",
            code,
        )

    private companion object {
        const val VIEW = "tenant_data_key.view"
        const val ROTATE = "tenant_data_key.rotate"
    }
}
