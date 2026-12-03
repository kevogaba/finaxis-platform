package com.finaxis.platform.config

import com.finaxis.platform.config.DatabaseApplicationRoleProperties.Mode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component
import java.sql.Connection
import javax.sql.DataSource

/**
 * Refuses to start while the application's pool is connected as a role that can modify the
 * ledger (issue #359, `V42`): the owner of `journal_line`, a member of that owner, a superuser,
 * or any role holding `UPDATE` on `journal_line`. PostgreSQL never applies a `REVOKE` to the
 * owner or a superuser, so such a connection would run with every ledger `REVOKE` moot and
 * nothing would say so. The likeliest way there is an upgrade: before `V42`
 * `FINAXIS_DATASOURCE_USERNAME` was the owner, and adding `FINAXIS_FLYWAY_*` while leaving it
 * unchanged would otherwise deploy green.
 *
 * A bean because no property can express it: `spring.datasource.*` and `spring.flyway.*` name the
 * roles but nothing in Spring Boot, Flyway or HikariCP compares the pool's role with the table
 * owner (their configuration metadata has no such key), and a Hikari `connection-test-query` or
 * `connection-init-sql` cannot fail the start with an explanation. Listed in
 * `docs/development/configuration-properties.md`.
 *
 * It runs once, after every singleton exists and so after Flyway, and acts only when a
 * [DataSource] exists, the database is PostgreSQL and `public.journal_line` exists: a context
 * without a database, or a database not yet migrated, is left alone. The message names the
 * operator step and never the URL or a credential. `finaxis.database.application-role-check`
 * (`FAIL`, `WARN`, `OFF`) is the escape hatch for local experiments.
 */
@Component
class DatabaseApplicationRoleCheck(
    private val dataSource: ObjectProvider<DataSource>,
    private val properties: DatabaseApplicationRoleProperties,
) : SmartInitializingSingleton {
    /** Checks the pool's role once per start; see the class KDoc. */
    override fun afterSingletonsInstantiated() {
        if (properties.applicationRoleCheck == Mode.OFF) {
            return
        }
        val source = dataSource.ifAvailable ?: return
        val reasons = source.connection.use(::ledgerWriteReasons)
        if (reasons.isEmpty()) {
            return
        }
        val message =
            "The application's database connection can modify the ledger (" +
                reasons.joinToString("; ") +
                "), so PostgreSQL would not apply V42's REVOKEs to it. Connect the pool as a " +
                "LOGIN member of the application role (FINAXIS_DATASOURCE_USERNAME, e.g. " +
                "finaxis_app_login) and keep the schema owner for Flyway only " +
                "(FINAXIS_FLYWAY_USERNAME): see docs/operations/coolify-deployment.md, " +
                "\"Database roles\". finaxis.database.application-role-check=WARN or OFF " +
                "overrides this check."
        check(properties.applicationRoleCheck != Mode.FAIL) { message }
        log.error(message)
    }

    private fun ledgerWriteReasons(connection: Connection): List<String> {
        if (!connection.metaData.databaseProductName.equals(POSTGRESQL, ignoreCase = true)) {
            return emptyList()
        }
        return connection.prepareStatement(LEDGER_ROLE_QUERY).use { statement ->
            statement.executeQuery().use { row ->
                if (!row.next()) {
                    return emptyList()
                }
                buildList {
                    if (row.getBoolean("owns")) add("it owns journal_line")
                    if (!row.getBoolean("owns") && row.getBoolean("member")) {
                        add("it is a member of the role that owns journal_line")
                    }
                    if (row.getBoolean("superuser")) add("it is a superuser")
                    if (row.getBoolean("can_update")) add("it holds UPDATE on journal_line")
                }
            }
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(DatabaseApplicationRoleCheck::class.java)

        const val POSTGRESQL = "PostgreSQL"

        /** One row when the ledger exists, none before Flyway has created it. */
        val LEDGER_ROLE_QUERY =
            """
            SELECT t.tableowner = current_user AS owns,
                   pg_has_role(current_user, t.tableowner, 'MEMBER') AS member,
                   (SELECT r.rolsuper FROM pg_roles r WHERE r.rolname = current_user) AS superuser,
                   has_table_privilege(current_user, 'public.journal_line', 'UPDATE') AS can_update
            FROM pg_tables t
            WHERE t.schemaname = 'public' AND t.tablename = 'journal_line'
            """.trimIndent()
    }
}
