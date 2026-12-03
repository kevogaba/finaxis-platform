package com.finaxis.platform.config

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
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
