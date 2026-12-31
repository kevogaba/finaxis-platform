package com.finaxis.platform.foundation

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ROLE
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `V42`'s role handling, proved by migrating scratch databases of the shared server from empty
 * with the application's Flyway settings (issue #359).
 *
 * The suite's own databases are migrated by the server's superuser with the group role already in
 * place, as an operator would prepare a deployment. These probes cover what that leaves out: a
 * schema owner that is an ordinary role without `CREATEROLE` (the whole chain `V1`-`V42` must
 * apply as one), the refusal that names the operator step when that owner cannot create a missing
 * role, the migration creating the role itself when it may, and a placeholder that is not a plain
 * identifier. Each probe drops its databases and roles; roles are server-wide.
 */
class ApplicationRoleMigrationTests {
    private val suffix = uuidV7().toString().replace("-", "").takeLast(SUFFIX_LENGTH)

    @Test
    fun `an ordinary owner migrates everything, and is told to create a role it may not`() {
        val owner = "probe_owner_$suffix"
        val appRole = "probe_app_$suffix"
        val database = "probe_owned_$suffix"
        SharedTestContainers.executeAsSuperuser(
            "CREATE ROLE $owner LOGIN PASSWORD '$owner' NOCREATEROLE",
            "CREATE DATABASE $database OWNER $owner",
        )
        try {
            val source =
                DriverManagerDataSource(SharedTestContainers.jdbcUrl(database), owner, owner)

            val failure = assertFailsWith<FlywayException> { flyway(source, appRole).migrate() }
            val message = generateSequence<Throwable>(failure) { it.cause }.joinToString { "$it" }
            assertTrue(message.contains("CREATE ROLE $appRole NOLOGIN"), message)
            val jdbc = JdbcTemplate(source)
            assertEquals("41", latestVersion(jdbc), "V42 rolls back whole; V1-V41 stay applied")

            SharedTestContainers.executeAsSuperuser("CREATE ROLE $appRole NOLOGIN")
            flyway(source, appRole).migrate()

            assertEquals(LATEST_VERSION, latestVersion(jdbc), "V42 and every later migration")
            assertFalse(privilege(jdbc, appRole, "journal_line", "UPDATE"))
            assertFalse(privilege(jdbc, appRole, "journal_entry", "DELETE"))
            assertTrue(privilege(jdbc, appRole, "journal_line", "INSERT"))
            assertTrue(privilege(jdbc, appRole, "gl_account", "UPDATE"))
            assertEquals(
                listOf(false, false, true),
                listOf("'$appRole'" to "public", "'public'" to "public", "'$appRole'" to RUNTIME)
                    .map { (role, schema) ->
                        jdbc.queryForObject(
                            "SELECT has_schema_privilege($role, '$schema', 'CREATE')",
                            Boolean::class.java,
                        )!!
                    },
                "an ordinary owner of the database revokes CREATE on public from the application " +
                    "role and PUBLIC, and grants it on the application's own schema",
            )
            jdbc.execute("CREATE TABLE probe_later (id int)")
            assertTrue(
                privilege(jdbc, appRole, "probe_later", "DELETE"),
                "default privileges cover a table the owner creates after V42",
            )
        } finally {
            SharedTestContainers.executeAsSuperuser(
                "DROP DATABASE IF EXISTS $database WITH (FORCE)",
                "DROP ROLE IF EXISTS $appRole",
                "DROP ROLE IF EXISTS $owner",
            )
        }
    }

    @Test
    fun `an owner that may create roles creates the missing group role as NOLOGIN`() {
        val appRole = "probe_created_$suffix"
        val database = "probe_created_$suffix"
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $database")
        try {
            val (user, password) = SharedTestContainers.superuser
            val source =
                DriverManagerDataSource(SharedTestContainers.jdbcUrl(database), user, password)

            flyway(source, appRole).migrate()

            val jdbc = JdbcTemplate(source)
            assertEquals(
                listOf(false),
                jdbc.queryForList(
                    "SELECT rolcanlogin FROM pg_roles WHERE rolname = ?",
                    Boolean::class.java,
                    appRole,
                ),
            )
            assertTrue(privilege(jdbc, appRole, "posting_request", "INSERT"))
            assertFalse(privilege(jdbc, appRole, "posting_request", "UPDATE"))
        } finally {
            SharedTestContainers.executeAsSuperuser(
                "DROP DATABASE IF EXISTS $database WITH (FORCE)",
                "DROP ROLE IF EXISTS $appRole",
            )
        }
    }

    @Test
    fun `a placeholder that is not a plain lower-case identifier is refused`() {
        val database = "probe_invalid_$suffix"
        SharedTestContainers.executeAsSuperuser("CREATE DATABASE $database")
        try {
            val (user, password) = SharedTestContainers.superuser
            val source =
                DriverManagerDataSource(SharedTestContainers.jdbcUrl(database), user, password)

            val failure =
                assertFailsWith<FlywayException> { flyway(source, "Finaxis-App").migrate() }

            val message = generateSequence<Throwable>(failure) { it.cause }.joinToString { "$it" }
            assertTrue(message.contains("is not a lower-case SQL identifier"), message)
        } finally {
            SharedTestContainers.executeAsSuperuser(
                "DROP DATABASE IF EXISTS $database WITH (FORCE)",
            )
        }
    }

    /** The application's settings (`application.yaml`): the lock and the placeholder. */
    private fun flyway(
        source: DriverManagerDataSource,
        appRole: String,
    ): Flyway =
        Flyway
            .configure()
            .configuration(
                mapOf(
                    "flyway.postgresql.transactional.lock" to "false",
                    "flyway.placeholders.app-role" to appRole,
                ),
            ).dataSource(source)
            .locations("classpath:db/migration")
            .load()

    private fun latestVersion(jdbc: JdbcTemplate): String =
        jdbc.queryForObject(
            "SELECT version FROM flyway_schema_history WHERE success " +
                "ORDER BY installed_rank DESC LIMIT 1",
            String::class.java,
        )!!

    private fun privilege(
        jdbc: JdbcTemplate,
        role: String,
        table: String,
        privilege: String,
    ): Boolean =
        jdbc.queryForObject(
            "SELECT has_table_privilege(?, ?, ?)",
            Boolean::class.java,
            role,
            table,
            privilege,
        )!!

    private companion object {
        const val SUFFIX_LENGTH = 12
        const val RUNTIME = "platform_runtime"

        /** The highest migration; a later migration raises it. */
        const val LATEST_VERSION = "146"
    }
}
