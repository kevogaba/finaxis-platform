package com.finaxis.platform.config

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration
import org.springframework.boot.jdbc.DataSourceBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Import
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.SimpleDriverDataSource
import org.springframework.test.context.TestConstructor
import java.util.Properties
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DatabaseApplicationRoleCheck] against real connections (issue #359): a context whose pool is
 * connected as the ledger's owner (here the server's superuser, as compose's `finaxis` is) does not
 * start, and says what to change without echoing the URL or a credential; the application role
 * starts; `WARN` and `OFF` start; and a database Flyway has not migrated yet is left alone.
 *
 * Each case refreshes a context holding only the check, its properties and the given
 * [DataSource], which is what the check sees in the application.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DatabaseApplicationRoleCheckIntegrationTests(
    private val database: IsolatedPostgresDatabase,
    private val dataSource: DataSource,
) {
    @Test
    fun `a context connected as the owner is refused and told the operator step`() {
        contextOn(database.ownerDataSource).run { context ->
            val failure = assertNotNull(context.startupFailure, "the owner must not start")
            val message =
                generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") {
                    it.message.orEmpty()
                }
            assertTrue("it owns journal_line" in message, message)
            assertTrue("it is a superuser" in message, message)
            assertTrue("FINAXIS_DATASOURCE_USERNAME" in message, message)
            assertTrue("Database roles" in message, message)
            val (_, password) = SharedTestContainers.superuser
            assertFalse(password in message, "the message must not echo a credential")
            assertFalse("jdbc:" in message, "the message must not echo the URL")
        }
    }

    @Test
    fun `the application role starts`() {
        contextOn(dataSource).run { context -> assertNull(context.startupFailure) }
    }

    @Test
    fun `WARN and OFF let the owner start`() {
        listOf("WARN", "OFF").forEach { mode ->
            contextOn(database.ownerDataSource)
                .withPropertyValues("finaxis.database.application-role-check=$mode")
                .run { context -> assertNull(context.startupFailure, mode) }
        }
    }

    @Test
    fun `a database that Flyway has not migrated yet is left alone`() {
        val empty = SharedTestContainers.newDatabase()
        try {
            contextOn(empty.ownerDataSource).run { context -> assertNull(context.startupFailure) }
        } finally {
            empty.close()
        }
    }

    @Test
    fun `Flyway's connection derived from the pool does not inherit the pool's search_path`() {
        // Production sets spring.flyway.user and no URL, so Spring Boot derives Flyway's
        // connection from the pool. The pool puts platform_runtime first on its search_path;
        // Flyway must not, or its history table and every migration would land there.
        //
        // This proves the derivation helper alone (what `FlywayAutoConfiguration` calls); the next
        // test proves it end to end, through the auto-configuration, against a real database.
        val pool = HikariDataSource()
        pool.jdbcUrl = "jdbc:postgresql://localhost:5432/platform"
        pool.addDataSourceProperty("currentSchema", "platform_runtime,public")
        val derived =
            DataSourceBuilder
                .derivedFrom(pool)
                .type(SimpleDriverDataSource::class.java)
                .username("owner")
                .build()
        assertEquals(
            Properties(),
            derived.connectionProperties ?: Properties(),
            "the derived connection carries only the URL and the credentials",
        )
        assertFalse("currentSchema" in derived.url.orEmpty())
        pool.close()
    }

    @Test
    fun `Flyway under the production properties migrates into public, not the pool's schema`() {
        // The shape production has: a pool whose search_path leads with platform_runtime (which
        // exists once V42 has run, so it must here, or a leaked path would fall through to
        // public and the test could not tell), and Flyway configured by a user alone. The probe
        // migration creates one table unqualified: the schema it lands in is the schema Flyway's
        // connection resolved, and so is its history table's.
        val scratch = SharedTestContainers.newDatabase()
        val pool = HikariDataSource()
        try {
            scratch.ownerDsl.execute("CREATE SCHEMA platform_runtime")
            pool.jdbcUrl = scratch.jdbcUrl
            pool.username = scratch.username
            pool.password = scratch.password
            pool.addDataSourceProperty("currentSchema", "platform_runtime,public")
            val (owner, ownerPassword) = SharedTestContainers.superuser

            ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration::class.java))
                .withBean(DataSource::class.java, { DelegatingDataSource(pool) })
                .withPropertyValues(
                    "spring.flyway.user=$owner",
                    "spring.flyway.password=$ownerPassword",
                    "spring.flyway.locations=classpath:db/flyway-search-path-probe",
                ).run { context -> assertNull(context.startupFailure) }

            val schemaOf =
                scratch.ownerDsl
                    .fetch(
                        "SELECT table_name, table_schema FROM information_schema.tables " +
                            "WHERE table_name IN ('search_path_probe', 'flyway_schema_history')",
                    ).associate { it.get(0, String::class.java) to it.get(1, String::class.java) }
            assertEquals(
                mapOf("search_path_probe" to "public", "flyway_schema_history" to "public"),
                schemaOf,
                "Flyway's connection must not inherit the pool's search_path",
            )
        } finally {
            pool.close()
            scratch.close()
        }
    }

    private fun contextOn(source: DataSource) =
        ApplicationContextRunner()
            .withUserConfiguration(CheckOnly::class.java)
            // Wrapped: the runner closes its context, and Spring would infer close() on a bare
            // HikariDataSource and shut the cached application context's pool with it.
            .withBean(DataSource::class.java, { DelegatingDataSource(source) })
}

/**
 * The check and its properties, nothing else. Not a `@Configuration`: nested in the test class it
 * would replace the `@SpringBootTest` application, and top-level the component scan would find it.
 */
@EnableConfigurationProperties(DatabaseApplicationRoleProperties::class)
@Import(DatabaseApplicationRoleCheck::class)
class CheckOnly
