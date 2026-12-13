package com.finaxis.platform.config

import com.finaxis.platform.config.DatabaseApplicationRoleProperties.Mode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component
import java.sql.Connection
import javax.sql.DataSource
import java.sql.Array as SqlArray

/**
 * Refuses to start while the application's pool is connected as a role that can modify the
 * ledger (issue #359, `V42`; widened by #391): the owner of `journal_line`, a member of that owner,
 * a superuser, or a role holding more on a table `V42` narrows than `V42` leaves it
 * ([NarrowedTablePrivileges]): `UPDATE`, `DELETE` or `TRUNCATE` at table level (on
 * `journal_entry` too, whose mutable `line_count` V50's line-count key and V46's commit-time check
 * trust, ADR 0052), or a
 * column-level `UPDATE` beyond `posting_request`'s and the reconciliation evidence's documented
 * columns. PostgreSQL never applies a `REVOKE` to the owner or a superuser, so such a connection
 * would run with every ledger `REVOKE` moot and nothing would say so. The likeliest way there is an
 * upgrade: before `V42` `FINAXIS_DATASOURCE_USERNAME` was the owner, and adding `FINAXIS_FLYWAY_*`
 * while leaving it unchanged would otherwise deploy green. It also logs at `ERROR`, with the
 * operator step, starter-managed tables (JobRunr, the Namastack outbox, Spring Modulith's
 * `event_publication`) left in schema `public` by a release before `V42`: the starters shadow them
 * with new, empty tables in `platform_runtime`, so the pending jobs, outbox records and events stay
 * unprocessed until an operator moves them. That is never a refusal, in any mode: a refusal would
 * strand a deployment whose shadows already hold live rows, and the escape hatch for it would also
 * relax the ledger refusal (`OFF` skips the whole check, so it logs nothing and does not even ask
 * for the [DataSource]).
 *
 * A bean because no property can express it: `spring.datasource.*` and `spring.flyway.*` name the
 * roles but nothing in Spring Boot, Flyway or HikariCP compares the pool's role with the table
 * owner (their configuration metadata has no such key), and a Hikari `connection-test-query` or
 * `connection-init-sql` cannot fail the start with an explanation. Listed in
 * `docs/development/configuration-properties.md`.
 *
 * It runs once, after every singleton exists and so after Flyway (and after the starters have
 * created their tables, which is why tables left in `public` call for the move described in
 * `docs/operations/coolify-deployment.md`), and acts only when a [DataSource] exists, the database
 * is PostgreSQL and `public.journal_line` exists: a context without a database, or a database not
 * yet migrated, is left alone. Every catalogue relation it reads is `pg_catalog`-qualified. The
 * message names the operator step and never the URL or a credential.
 * `finaxis.database.application-role-check` (`FAIL`, `WARN`, `OFF`) is the escape hatch for local
 * experiments.
 */
@Component
class DatabaseApplicationRoleCheck(
    private val dataSource: ObjectProvider<DataSource>,
    private val properties: DatabaseApplicationRoleProperties,
) : SmartInitializingSingleton {
    /** Checks the pool's role once per start; see the class KDoc. */
    override fun afterSingletonsInstantiated() {
        // The mode first: OFF touches nothing, not even the pool bean (#405).
        if (properties.applicationRoleCheck == Mode.OFF) return
        val source = dataSource.ifAvailable ?: return
        val findings = source.connection.use(::findings) ?: return
        // A deployment step left undone, never a refusal: the starters run on regardless.
        findings.starterTables.takeIf { it.isNotEmpty() }?.let { log.error(starterMessage(it)) }
        if (findings.ledger.isNotEmpty()) {
            val message = ledgerMessage(findings.ledger) + OVERRIDE
            check(properties.applicationRoleCheck != Mode.FAIL) { message }
            log.error(message)
        }
    }

    /** What the check found; `null` when there is nothing to check. */
    private class Findings(
        val ledger: List<String>,
        val starterTables: List<String>,
    )

    private fun findings(connection: Connection): Findings? {
        if (!connection.metaData.databaseProductName.equals(POSTGRESQL, ignoreCase = true)) {
            return null
        }
        val structural =
            connection.prepareStatement(LEDGER_ROLE_QUERY).use { statement ->
                statement.executeQuery().use { row ->
                    if (!row.next()) {
                        return null
                    }
                    buildList {
                        if (row.getBoolean("owns")) add("it owns journal_line")
                        if (!row.getBoolean("owns") && row.getBoolean("member")) {
                            add("it is a member of the role that owns journal_line")
                        }
                        if (row.getBoolean("superuser")) add("it is a superuser")
                    }
                }
            }
        // An owner, a member of the owner or a superuser holds everything; listing it adds nothing.
        val ledger = structural.ifEmpty { privilegeReasons(connection) }
        return Findings(ledger, starterTablesInPublic(connection))
    }

    private fun privilegeReasons(connection: Connection): List<String> {
        val tables = NarrowedTablePrivileges.TABLES
        val tableNames = connection.createArrayOf("text", tables.keys.toTypedArray())
        val held =
            query(connection, TABLE_PRIVILEGE_QUERY, tableNames).filter { (table, privilege) ->
                privilege !in tables.getValue(table).tablePrivileges
            }
        val updatableTables = held.filter { it.second == UPDATE }.map { it.first }.toSet()
        val columns =
            query(connection, COLUMN_UPDATE_QUERY, tableNames).filter { (table, column) ->
                val narrowed = tables.getValue(table)
                table !in updatableTables &&
                    UPDATE !in narrowed.tablePrivileges &&
                    column !in narrowed.updatableColumns
            }
        return held
            .groupBy({ it.second }, { it.first })
            .map { (privilege, onTables) ->
                "it holds $privilege on ${onTables.sorted().joinToString(", ")}"
            } +
            columns
                .groupBy({ it.first }, { it.second })
                .toSortedMap()
                .map { (table, onColumns) ->
                    "it may UPDATE $table (${onColumns.sorted().joinToString(", ")})"
                }
    }

    private fun starterTablesInPublic(connection: Connection): List<String> {
        val prefixes =
            connection.createArrayOf(
                "text",
                NarrowedTablePrivileges.STARTER_TABLE_PREFIXES.toTypedArray(),
            )
        return connection.prepareStatement(STARTER_TABLE_QUERY).use { statement ->
            statement.setArray(1, prefixes)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }
    }

    private fun query(
        connection: Connection,
        sql: String,
        tables: SqlArray,
    ): List<Pair<String, String>> =
        connection.prepareStatement(sql).use { statement ->
            statement.setArray(1, tables)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
            }
        }

    private fun ledgerMessage(reasons: List<String>): String =
        "The application's database connection can modify the ledger (" +
            reasons.joinToString("; ") +
            "), so PostgreSQL would not apply V42's REVOKEs to it. Connect the pool as a " +
            "LOGIN member of the application role (FINAXIS_DATASOURCE_USERNAME, e.g. " +
            "finaxis_app_login), keep the schema owner for Flyway only " +
            "(FINAXIS_FLYWAY_USERNAME) and grant that role nothing beyond V42: see " +
            "docs/operations/coolify-deployment.md, \"Database roles\"."

    private fun starterMessage(tables: List<String>): String =
        "Starter-managed tables are still in schema public (" + tables.joinToString(", ") +
            "): the starters use their own tables in platform_runtime, so the rows left in " +
            "public are not processed. Stop the application and move them to platform_runtime: " +
            "see " +
            "docs/operations/coolify-deployment.md, \"Database roles\"."

    private companion object {
        val log: Logger = LoggerFactory.getLogger(DatabaseApplicationRoleCheck::class.java)

        const val POSTGRESQL = "PostgreSQL"
        const val UPDATE = "UPDATE"
        const val OVERRIDE =
            " finaxis.database.application-role-check=WARN or OFF overrides this check."

        /** One row when the ledger exists, none before Flyway has created it. */
        val LEDGER_ROLE_QUERY =
            """
            SELECT t.tableowner = current_user AS owns,
                   pg_catalog.pg_has_role(current_user, t.tableowner, 'MEMBER') AS member,
                   (SELECT r.rolsuper FROM pg_catalog.pg_roles r
                    WHERE r.rolname = current_user) AS superuser
            FROM pg_catalog.pg_tables t
            WHERE t.schemaname = 'public' AND t.tablename = 'journal_line'
            """.trimIndent()

        /** Each write privilege the pool's role holds on each narrowed table that exists. */
        val TABLE_PRIVILEGE_QUERY =
            """
            SELECT c.relname, p.privilege
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            CROSS JOIN (VALUES ('UPDATE'), ('DELETE'), ('TRUNCATE')) AS p (privilege)
            WHERE n.nspname = 'public' AND c.relname = ANY (?)
              AND pg_catalog.has_table_privilege(current_user, c.oid, p.privilege)
            """.trimIndent()

        /** Each column of a narrowed table the pool's role may `UPDATE`, at any level. */
        val COLUMN_UPDATE_QUERY =
            """
            SELECT c.relname, a.attname
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
            WHERE n.nspname = 'public' AND c.relname = ANY (?)
              AND a.attnum > 0 AND NOT a.attisdropped
              AND pg_catalog.has_column_privilege(current_user, c.oid, a.attnum, 'UPDATE')
            """.trimIndent()

        /** Starter-managed tables (or views) in `public`, by name prefix. */
        val STARTER_TABLE_QUERY =
            """
            SELECT c.relname
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v')
              AND EXISTS (SELECT 1 FROM pg_catalog.unnest(?::text[]) AS p (prefix)
                          WHERE pg_catalog.starts_with(c.relname, p.prefix))
            ORDER BY c.relname
            """.trimIndent()
    }
}
