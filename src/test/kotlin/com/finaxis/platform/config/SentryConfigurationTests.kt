package com.finaxis.platform.config

import io.sentry.DataCollectionResolver
import io.sentry.ITransportFactory
import io.sentry.NoOpTransportFactory
import io.sentry.Sentry
import io.sentry.SentryOptions
import io.sentry.spring.boot4.SentryAutoConfiguration
import io.sentry.util.CookieUtils
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.info.GitProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.FileSystemResource
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Sentry as `application.yaml` configures it: the cache tracing, user information and git-commit
 * release options reach the SDK's [SentryOptions] when Sentry is enabled, an environment variable
 * turns each off, and no other data-collection category is switched on (the SDK's explicit mode
 * would otherwise default every unset category to on). Offline: the DSN is
 * unroutable and the transport is the SDK's no-op one, so nothing is sent.
 */
class SentryConfigurationTests {
    private val runner =
        ApplicationContextRunner()
            .withInitializer { context ->
                context.environment.propertySources.addLast(
                    YamlPropertySourceLoader()
                        .load(
                            "application",
                            FileSystemResource("src/main/resources/application.yaml"),
                        ).first(),
                )
            }.withConfiguration(AutoConfigurations.of(SentryAutoConfiguration::class.java))
            .withUserConfiguration(OfflineSentryConfiguration::class.java)
            .withPropertyValues("sentry.enabled=true", "sentry.dsn=https://key@o0.ingest.invalid/0")

    @AfterEach
    fun closeSentry() {
        Sentry.close()
    }

    @Test
    fun `the three options reach the SDK and the release is the git commit id`() {
        runner.run { context ->
            val options = context.getBean(SentryOptions::class.java)

            assertTrue(options.isEnableCacheTracing)
            assertEquals(true, options.dataCollection.userInfo)
            assertEquals(COMMIT_ID, options.release)
        }
    }

    @Test
    fun `an event carries the request and trace identifiers of its log line as tags`() {
        runner.run { context ->
            assertEquals(
                listOf("requestId", "traceId"),
                context.getBean(SentryOptions::class.java).contextTags,
            )
        }
    }

    @Test
    fun `production names one environment for errors, traces and logs`() {
        assertEquals("production" to "production", productionEnvironments())
        assertEquals(
            "staging" to "staging",
            productionEnvironments("FINAXIS_DEPLOYMENT_ENVIRONMENT" to "staging"),
        )
    }

    /** The environment of a Sentry event and of the OpenTelemetry resource, under production. */
    private fun productionEnvironments(
        vararg variables: Pair<String, String>,
    ): Pair<String?, String?> {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(MapPropertySource("test", mapOf(*variables)))
        listOf("application-production.yaml", "application.yaml").forEach { file ->
            environment.propertySources.addLast(
                YamlPropertySourceLoader()
                    .load(file, FileSystemResource("src/main/resources/$file"))
                    .first(),
            )
        }
        return environment.getProperty("sentry.environment") to
            environment.getProperty(
                "management.opentelemetry.resource-attributes.deployment.environment.name",
            )
    }

    @Test
    fun `only user information differs from the state before data collection was configured`() {
        runner.run { context ->
            assertOnlyUserInfoDiffers(context.getBean(SentryOptions::class.java), userInfo = true)
        }
    }

    @Test
    fun `with user information off everything equals the state before data collection`() {
        runner.withPropertyValues("FINAXIS_SENTRY_DATA_COLLECTION_USER_INFO=false").run { context ->
            assertOnlyUserInfoDiffers(context.getBean(SentryOptions::class.java), userInfo = false)
        }
    }

    @Test
    fun `cookies, database data, bodies and file paths are not collected`() {
        runner.run { context ->
            val options = context.getBean(SentryOptions::class.java)
            val resolver = options.dataCollectionResolver

            assertEquals(baselineResolver().cookies, resolver.cookies)
            assertEquals(
                baselineCookies(),
                CookieUtils.filterCookies("customer_details=confidential", options),
            )
            assertFalse(resolver.isDatabaseQueryData)
            assertFalse(resolver.isFilePaths)
            assertFalse(resolver.isIncomingRequestBody)
            assertFalse(resolver.isOutgoingRequestBody)
            assertFalse(resolver.isIncomingResponseBody)
            assertFalse(resolver.isOutgoingResponseBody)
        }
    }

    /**
     * Setting any data-collection field makes the SDK resolve every unset category to ON, so the
     * test enumerates every zero-argument resolver method: a category a later SDK adds fails here
     * until `application.yaml` pins it.
     */
    private fun assertOnlyUserInfoDiffers(
        options: SentryOptions,
        userInfo: Boolean,
    ) {
        val resolver = options.dataCollectionResolver
        val baseline = baselineResolver()
        val methods =
            DataCollectionResolver::class.java.methods.filter {
                it.parameterCount == 0 && it.declaringClass == DataCollectionResolver::class.java
            }
        assertTrue(methods.size > 10, "the resolver's methods were not found")

        methods.forEach { method ->
            val expected =
                when (method.name) {
                    "isUserInfo" -> userInfo

                    "isDataCollectionConfigured" -> true

                    // On before the change (the SDK's "legacy always" outcome); now off, stricter.
                    in PINNED_OFF_STRICTER_THAN_BEFORE -> false

                    else -> method.invoke(baseline)
                }
            assertEquals(expected, method.invoke(resolver), method.name)
        }
    }

    // The legacy `sendDefaultPii = false` is the reference these tests compare against, so the
    // deprecated setter is the thing under test, with no replacement that builds the same baseline.
    @Suppress("DEPRECATION")
    private fun baselineResolver(): DataCollectionResolver =
        SentryOptions().apply { isSendDefaultPii = false }.dataCollectionResolver

    // See baselineResolver: the deprecated legacy switch is the comparison baseline.
    @Suppress("DEPRECATION")
    private fun baselineCookies(): String? =
        CookieUtils.filterCookies(
            "customer_details=confidential",
            SentryOptions().apply { isSendDefaultPii = false },
        )

    @Test
    fun `each environment variable turns its option off`() {
        runner
            .withPropertyValues(
                "FINAXIS_SENTRY_ENABLE_CACHE_TRACING=false",
                "FINAXIS_SENTRY_DATA_COLLECTION_USER_INFO=false",
                "FINAXIS_SENTRY_USE_GIT_COMMIT_ID_AS_RELEASE=false",
            ).run { context ->
                val options = context.getBean(SentryOptions::class.java)

                assertFalse(options.isEnableCacheTracing)
                assertEquals(false, options.dataCollection.userInfo)
                assertTrue(options.release == null || options.release != COMMIT_ID)
            }
    }

    @Configuration(proxyBeanMethods = false)
    class OfflineSentryConfiguration {
        @Bean
        fun transportFactory(): ITransportFactory = NoOpTransportFactory.getInstance()

        @Bean
        fun gitProperties(): GitProperties =
            GitProperties(Properties().apply { setProperty("commit.id", COMMIT_ID) })
    }

    private companion object {
        const val COMMIT_ID = "0123456789abcdef0123456789abcdef01234567"

        val PINNED_OFF_STRICTER_THAN_BEFORE =
            setOf(
                "isOutgoingRequestBody",
                "isIncomingResponseBody",
                "isGraphqlDocumentWithLegacyAlways",
                "isGraphqlVariablesWithLegacyAlways",
            )
    }
}
