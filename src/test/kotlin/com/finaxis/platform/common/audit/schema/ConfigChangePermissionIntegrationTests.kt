package com.finaxis.platform.common.audit.schema

import com.finaxis.platform.PostgresTestConfiguration
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The `config_change.view` permission `V60` seeds (#504, ADR 0060 D9; ERD "Permissions: the
 * `42000000-…` block", id `…004`): its metadata, that it requires no view, and the roles that
 * hold it, which are the administrators only.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ConfigChangePermissionIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
) {
    @Test
    fun `config change view is a medium tenant view in the audit module`() {
        val row =
            jdbcTemplate.queryForMap(
                "SELECT id::text AS id, module_code, risk_level, status, kind, grant_scope " +
                    "FROM permission WHERE permission_code = 'config_change.view'",
            )

        assertEquals(
            mapOf(
                "id" to "42000000-0000-0000-0000-000000000004",
                "module_code" to "audit",
                "risk_level" to "MEDIUM",
                "status" to "ACTIVE",
                "kind" to "VIEW",
                "grant_scope" to "TENANT",
            ),
            row,
        )
    }

    @Test
    fun `a view requires no other view`() {
        assertEquals(
            0L,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM permission_view_requirement r JOIN permission p " +
                    "ON p.id = r.permission_id WHERE p.permission_code = 'config_change.view'",
                Long::class.java,
            ),
        )
    }

    /**
     * The seeded tenant administrators' upgrade grant is proven by
     * `ConfigChangePermissionMigrationTests`, which runs the permission section against seeded
     * tenants. The assertions in this class see only the bootstrap roles, so the tenant-admin
     * check below is vacuous until an approved tenant exists in the context's database.
     */
    @Test
    fun `only the administrator roles hold config change view`() {
        val holders =
            jdbcTemplate
                .queryForList(
                    "SELECT DISTINCT r.role_code FROM role_permission rp " +
                        "JOIN role r ON r.id = rp.role_id " +
                        "JOIN permission p ON p.id = rp.permission_id " +
                        "WHERE p.permission_code = 'config_change.view' AND r.system_role",
                    String::class.java,
                ).toSet()

        // TENANT_ADMIN is seeded per approved tenant (OrganisationBootstrapDefaults), so it may
        // be absent from this context's database; whatever holds the code must be an admin role.
        assertTrue(holders.containsAll(setOf("PLATFORM_SUPER_ADMIN", "local-admin")), "$holders")
        assertTrue(
            setOf("PLATFORM_SUPER_ADMIN", "TENANT_ADMIN", "local-admin").containsAll(holders),
            "$holders",
        )
    }

    /** Vacuous in this context without an approved tenant; see the KDoc above. */
    @Test
    fun `no seeded tenant administrator lacks config change view`() {
        assertEquals(
            0L,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM role r WHERE r.system_role " +
                    "AND r.role_code = 'TENANT_ADMIN' " +
                    "AND r.organisation_id <> '00000000-0000-0000-0000-000000000000' " +
                    "AND NOT EXISTS (SELECT 1 FROM role_permission rp JOIN permission p " +
                    "ON p.id = rp.permission_id WHERE rp.role_id = r.id " +
                    "AND p.permission_code = 'config_change.view')",
                Long::class.java,
            ),
        )
    }

    @Test
    fun `platform super admin holds config change view`() {
        assertEquals(
            1L,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM role_permission rp JOIN permission p " +
                    "ON p.id = rp.permission_id " +
                    "WHERE p.permission_code = 'config_change.view' AND rp.role_id = ?::uuid",
                Long::class.java,
                PLATFORM_SUPER_ADMIN,
            ),
        )
    }

    private companion object {
        const val PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"
    }
}
