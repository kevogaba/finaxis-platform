package com.finaxis.platform.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.flyway.autoconfigure.FlywayProperties
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.env.StandardEnvironment
import kotlin.test.assertEquals

/**
 * The database connection settings have no default in the `production` profile (#397).
 *
 * The shared `application.yaml` defaults them to the local `compose.yaml` database so development
 * and the integration suites boot; `application-production.yaml` names each environment variable
 * with nothing after it, so production binds what the deployment supplies and never a password
 * every clone of this repository knows: without one, the property it feeds binds the unresolved
 * placeholder, which no default would leave. That such a start fails is
 * `ProductionDatabaseStartupTests`' real start. The cases read no host environment variable.
 */
class ProductionDatabaseSettingsTests {
    @Test
    fun `production binds the five supplied database settings`() {
        context(PRODUCTION_LOCATIONS, *supplied().toTypedArray()).use { context ->
            val dataSource = context.getBean(DataSourceProperties::class.java)
            val flyway = context.getBean(FlywayProperties::class.java)
            assertEquals("jdbc:postgresql://db.example.test:5432/platform", dataSource.url)
            assertEquals("value-of-FINAXIS_DATASOURCE_USERNAME", dataSource.username)
            assertEquals("value-of-FINAXIS_DATASOURCE_PASSWORD", dataSource.password)
            assertEquals("value-of-FINAXIS_FLYWAY_USERNAME", flyway.user)
            assertEquals("value-of-FINAXIS_FLYWAY_PASSWORD", flyway.password)
        }
    }

    @ParameterizedTest(name = "production binds {1} as the literal placeholder without {0}")
    @CsvSource(
        "FINAXIS_DATASOURCE_URL, spring.datasource.url",
        "FINAXIS_DATASOURCE_USERNAME, spring.datasource.username",
        "FINAXIS_DATASOURCE_PASSWORD, spring.datasource.password",
        "FINAXIS_FLYWAY_USERNAME, spring.flyway.user",
        "FINAXIS_FLYWAY_PASSWORD, spring.flyway.password",
    )
    fun `production has no default for any database setting`(
        missing: String,
        property: String,
    ) {
        context(PRODUCTION_LOCATIONS, *supplied(except = missing).toTypedArray()).use { context ->
            val dataSource = context.getBean(DataSourceProperties::class.java)
            val flyway = context.getBean(FlywayProperties::class.java)
            val bound =
                mapOf(
                    "spring.datasource.url" to dataSource.url,
                    "spring.datasource.username" to dataSource.username,
                    "spring.datasource.password" to dataSource.password,
                    "spring.flyway.user" to flyway.user,
                    "spring.flyway.password" to flyway.password,
                )
            // The binder keeps an unresolvable placeholder as text: a default would replace it.
            assertEquals("\${$missing}", bound.getValue(property))
        }
    }

    @Test
    fun `the shared profile keeps the local compose database defaults`() {
        context(BASE_LOCATION).use { context ->
            val dataSource = context.getBean(DataSourceProperties::class.java)
            val flyway = context.getBean(FlywayProperties::class.java)
            assertEquals("jdbc:postgresql://localhost:5433/platform", dataSource.url)
            assertEquals("finaxis_app_login", dataSource.username)
            assertEquals("finaxis_app_login", dataSource.password)
            assertEquals("finaxis", flyway.user)
            assertEquals("finaxis", flyway.password)
        }
    }

    @Test
    fun `the local profile keeps the local compose database defaults`() {
        context(LOCAL_LOCATIONS, profile = "local").use { context ->
            val dataSource = context.getBean(DataSourceProperties::class.java)
            val flyway = context.getBean(FlywayProperties::class.java)
            assertEquals("jdbc:postgresql://localhost:5433/platform", dataSource.url)
            assertEquals("finaxis_app_login", dataSource.username)
            assertEquals("finaxis", flyway.user)
        }
    }

    private fun supplied(except: String? = null): List<String> =
        SETTINGS.filter { it != except }.map { name ->
            if (name == URL_ENV) {
                "$name=jdbc:postgresql://db.example.test:5432/platform"
            } else {
                "$name=value-of-$name"
            }
        }

    private fun context(
        locations: String,
        vararg properties: String,
        profile: String? = if (locations == PRODUCTION_LOCATIONS) "production" else null,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatabaseSettingsTestApplication::class.java)
            .environment(WithoutHostVariables())
            .apply { profile?.let { profiles(it) } }
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=$locations",
                *properties.map { "--$it" }.toTypedArray(),
            )

    /**
     * An environment without the host's system properties and environment variables, so a
     * `FINAXIS_*` variable set on the machine running the suite cannot satisfy or mask a case:
     * only the files and the command-line arguments each case passes are read.
     */
    private class WithoutHostVariables : StandardEnvironment() {
        override fun customizePropertySources(propertySources: MutablePropertySources) = Unit
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(
        DataSourceProperties::class,
        FlywayProperties::class,
    )
    private class DatabaseSettingsTestApplication

    companion object {
        private const val URL_ENV = "FINAXIS_DATASOURCE_URL"
        private val SETTINGS =
            listOf(
                URL_ENV,
                "FINAXIS_DATASOURCE_USERNAME",
                "FINAXIS_DATASOURCE_PASSWORD",
                "FINAXIS_FLYWAY_USERNAME",
                "FINAXIS_FLYWAY_PASSWORD",
            )
        private const val BASE_LOCATION = "optional:file:src/main/resources/application.yaml"
        private const val PRODUCTION_LOCATIONS =
            "$BASE_LOCATION,optional:file:src/main/resources/application-production.yaml"
        private const val LOCAL_LOCATIONS =
            "$BASE_LOCATION,optional:file:src/main/resources/application-local.yaml"
    }
}
