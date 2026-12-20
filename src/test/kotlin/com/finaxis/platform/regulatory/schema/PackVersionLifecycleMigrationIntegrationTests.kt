package com.finaxis.platform.regulatory.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `V68` (ADR 0060 Q18, readiness follow-up 11) left the grants and the functions as, re-read
 * from the catalogue. The application's own view is read through [appDsl] (`current_user` is the
 * login role, which inherits the group's privileges), and the owner's ACLs through [ownerDsl]. The
 * behaviour of the functions is proved in `PackVersionLifecycleGuardIntegrationTests`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionLifecycleMigrationIntegrationTests(
    private val appDsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val ownerDsl: DSLContext = database.ownerDsl

    @Test
    fun `the application role updates the stamps of a version and no lifecycle column`() {
        val columns =
            appDsl
                .fetch(
                    """
                    SELECT a.attname::text AS column_name
                    FROM pg_catalog.pg_attribute a
                    WHERE a.attrelid = 'public.regulatory_pack_version'::regclass
                      AND a.attnum > 0 AND NOT a.attisdropped
                      AND pg_catalog.has_column_privilege(current_user,
                          'public.regulatory_pack_version', a.attname, 'UPDATE')
                    ORDER BY a.attname
                    """.trimIndent(),
                ).map { it.get("column_name", String::class.java) }

        assertEquals(listOf("row_version", "updated_at", "updated_by"), columns)
        assertEquals(
            false,
            appDsl
                .fetchSingle(
                    "SELECT has_table_privilege(current_user, " +
                        "'public.regulatory_pack_version', 'UPDATE') AS held",
                ).get("held", Boolean::class.java),
            "no table-level UPDATE",
        )
    }

    @Test
    fun `the application role keeps SELECT and INSERT on a version and USAGE on the schema`() {
        val held =
            appDsl.fetchSingle(
                """
                SELECT has_table_privilege(current_user, 'public.regulatory_pack_version',
                           'SELECT') AS select_held,
                       has_table_privilege(current_user, 'public.regulatory_pack_version',
                           'INSERT') AS insert_held,
                       has_schema_privilege(current_user, 'regulatory_lifecycle', 'USAGE')
                       AS usage_held,
                       has_schema_privilege(current_user, 'regulatory_lifecycle', 'CREATE')
                       AS create_held
                """.trimIndent(),
            )
        assertTrue(held.get("select_held", Boolean::class.java) == true)
        assertTrue(held.get("insert_held", Boolean::class.java) == true)
        assertTrue(held.get("usage_held", Boolean::class.java) == true)
        assertEquals(false, held.get("create_held", Boolean::class.java))
    }

    @Test
    fun `PUBLIC holds no execute on the lifecycle functions and the owner keeps them`() {
        val acls =
            ownerDsl.fetch(
                """
                SELECT p.proname::text AS name,
                       EXISTS (SELECT 1 FROM pg_catalog.aclexplode(COALESCE(p.proacl,
                           pg_catalog.acldefault('f', p.proowner))) a
                           WHERE a.grantee = 0 AND a.privilege_type = 'EXECUTE') AS public_execute
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'regulatory_lifecycle'
                """.trimIndent(),
            )
        assertEquals(2, acls.size)
        for (acl in acls) {
            assertEquals(
                false,
                acl.get("public_execute", Boolean::class.java),
                "PUBLIC may not execute ${acl.get("name", String::class.java)}",
            )
        }
    }
}
