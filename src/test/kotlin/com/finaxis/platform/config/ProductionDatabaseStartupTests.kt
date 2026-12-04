package com.finaxis.platform.config

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.context.annotation.Import
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A `production` start without one of the five database settings fails (#397): a real start,
 * with Spring Boot's DataSource and Flyway auto-configuration on a database of the shared server.
 *
 * `application-production.yaml` names each variable with no default. Spring Boot's binder keeps an
 * unresolved placeholder as literal text (`PropertySourcesPlaceholdersResolver` ignores
 * unresolvable ones), so nothing refuses the setting while it is bound: the start fails where the
 * text is used. A literal URL has no driver, and a literal Flyway user or password is refused by
 * PostgreSQL while Flyway connects. A literal pool user or password is refused at the pool's first
 * connection, made at start by [DatabaseApplicationRoleCheck] (in the application, by the
 * starters before it too). Each case starts against a database already migrated, as an upgrade
 * does, so a pass cannot come from a migration the role may not run.
 *
 * The cases supply the four other settings correctly, so they fail only because the fifth is
 * missing. Without the production requirement, the two pool settings would fall back to the
 * `compose.yaml` defaults, which are this server's login role's, and the start would succeed. A
 * blank value (set but empty, common in Coolify) fails as well: an empty user or password is
 * refused by PostgreSQL, and an empty URL leaves Spring Boot looking for an embedded database.
 */
class ProductionDatabaseStartupTests {
    private lateinit var scratch: IsolatedPostgresDatabase

    @BeforeEach
    fun migratedDatabase() {
        scratch = SharedTestContainers.newDatabase()
        val (user, password) = SharedTestContainers.superuser
        Flyway
            .configure()
            .configuration(
                mapOf(
                    "flyway.postgresql.transactional.lock" to "false",
                    "flyway.placeholders.app-role" to SharedTestContainers.APP_ROLE,
                ),
            ).dataSource(scratch.jdbcUrl, user, password)
            .locations("classpath:db/migration")
            .load()
            .migrate()
    }

    @AfterEach
    fun dropDatabase() = scratch.close()

    @Test
    fun `production starts with the five settings supplied`() {
        assertNull(start(supplied()), "the baseline must start")
    }

    @ParameterizedTest(name = "production fails fast without {0}")
    @MethodSource("settings")
    fun `production fails fast without each database setting`(missing: String) {
        val failure = assertNotNull(start(supplied() - missing), "without $missing it must fail")

        // Why it failed, where that is stable: the literal placeholder reached the driver or the
        // server. A missing Flyway password is refused for the same reason a wrong default would
        // be, so only ProductionDatabaseSettingsTests can tell those apart.
        val chain = generateSequence(failure) { it.cause }.joinToString(" | ") { "$it" }
        val reason =
            mapOf(
                URL to "'url' must start with \"jdbc\"",
                POOL_USER to "authentication failed for user \"\${$POOL_USER}\"",
                POOL_PASSWORD to
                    "authentication failed for user \"${SharedTestContainers.APP_LOGIN_ROLE}\"",
                FLYWAY_USER to "authentication failed for user \"\${$FLYWAY_USER}\"",
                FLYWAY_PASSWORD to "authentication failed for user",
            ).getValue(missing)
        assertTrue(reason in chain, chain)
    }

    @ParameterizedTest(name = "production fails fast with {0} blank")
    @MethodSource("settings")
    fun `production fails fast with each database setting blank`(blank: String) {
        val failure = start(supplied() + (blank to ""))

        assertNotNull(failure, "a production start with $blank blank must fail")
    }

    private fun supplied(): Map<String, String> {
        val (user, password) = SharedTestContainers.superuser
        return mapOf(
            URL to scratch.jdbcUrl,
            POOL_USER to SharedTestContainers.APP_LOGIN_ROLE,
            // The server's login role has its own name as its password, as compose.yaml's has.
            POOL_PASSWORD to SharedTestContainers.APP_LOGIN_ROLE,
            FLYWAY_USER to user,
            FLYWAY_PASSWORD to password,
        )
    }

    private fun start(environment: Map<String, String>): Throwable? =
        runCatching {
            SpringApplicationBuilder(RealStart::class.java)
                .profiles("production")
                .web(WebApplicationType.NONE)
                .run(
                    "--spring.config.location=$LOCATIONS",
                    *environment.map { (name, value) -> "--$name=$value" }.toTypedArray(),
                ).close()
        }.exceptionOrNull()

    /** The DataSource and Flyway auto-configuration and the check that connects at start. */
    @ImportAutoConfiguration(DataSourceAutoConfiguration::class, FlywayAutoConfiguration::class)
    @Import(CheckOnly::class)
    class RealStart

    companion object {
        private const val URL = "FINAXIS_DATASOURCE_URL"
        private const val POOL_USER = "FINAXIS_DATASOURCE_USERNAME"
        private const val POOL_PASSWORD = "FINAXIS_DATASOURCE_PASSWORD"
        private const val FLYWAY_USER = "FINAXIS_FLYWAY_USERNAME"
        private const val FLYWAY_PASSWORD = "FINAXIS_FLYWAY_PASSWORD"
        private const val BASE = "optional:file:src/main/resources/application.yaml"
        private const val LOCATIONS =
            "$BASE,optional:file:src/main/resources/application-production.yaml"

        /** The five variables, one case each. */
        @JvmStatic
        fun settings(): List<String> =
            listOf(URL, POOL_USER, POOL_PASSWORD, FLYWAY_USER, FLYWAY_PASSWORD)
    }
}
