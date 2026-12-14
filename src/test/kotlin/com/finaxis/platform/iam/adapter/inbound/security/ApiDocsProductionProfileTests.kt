package com.finaxis.platform.iam.adapter.inbound.security

import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.FileSystemResource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What `application-production.yaml` makes of the documentation switches for a given container
 * environment, bound without booting a context: production serves nothing by default, one
 * variable turns the document, Scalar and public access on together, and each can still be set on
 * its own. The base profile serves everything, as local development needs.
 */
class ApiDocsProductionProfileTests {
    private fun bind(
        resource: String,
        environment: Map<String, String> = emptyMap(),
    ): ApiDocsProperties {
        val sources = MutablePropertySources()
        sources.addFirst(MapPropertySource("env", environment))
        // The profile file wins over the base file, as a profile does in the application.
        if (resource != BASE) {
            YamlPropertySourceLoader()
                .load("profile", ClassPathResource(resource))
                .forEach { sources.addLast(it) }
        }
        YamlPropertySourceLoader()
            .load("base", FileSystemResource(MAIN_BASE))
            .forEach { sources.addLast(it) }
        val binder =
            Binder(
                ConfigurationPropertySources.from(sources),
                org.springframework.boot.context.properties.bind
                    .PropertySourcesPlaceholdersResolver(sources),
            )
        return binder.bind("finaxis.security.api-docs", ApiDocsProperties::class.java).get()
    }

    @Test
    fun `the base profile serves the document, scalar and public access`() {
        val docs = bind(BASE)

        assertTrue(docs.enabled && docs.scalarEnabled && docs.publicAccessEnabled)
        assertTrue(docs.scalarServedPublicly)
    }

    @Test
    fun `production serves nothing unless it is asked to`() {
        val docs = bind("application-production.yaml")

        assertFalse(docs.enabled)
        assertFalse(docs.scalarServed)
        assertFalse(docs.publicAccessEnabled)
    }

    @Test
    fun `one variable turns on the document, scalar and public access together`() {
        val docs = bind("application-production.yaml", mapOf("FINAXIS_API_DOCS_ENABLED" to "true"))

        assertTrue(docs.enabled)
        assertTrue(docs.scalarServedPublicly, "a browser can render Scalar once docs are enabled")
    }

    @Test
    fun `each switch can still be set on its own`() {
        val env =
            mapOf(
                "FINAXIS_API_DOCS_ENABLED" to "true",
                "FINAXIS_SCALAR_ENABLED" to "false",
                "FINAXIS_API_DOCS_PUBLIC_ACCESS_ENABLED" to "false",
            )
        val docs = bind("application-production.yaml", env)

        assertTrue(docs.enabled)
        assertFalse(docs.scalarServed)
        assertFalse(docs.publicAccessEnabled)
        assertEquals(false, docs.scalarServedPublicly)
    }

    @Test
    fun `scalar alone cannot be served without the document it renders`() {
        val docs = bind("application-production.yaml", mapOf("FINAXIS_SCALAR_ENABLED" to "true"))

        assertTrue(docs.scalarEnabled)
        assertFalse(docs.scalarServed)
    }

    private companion object {
        // The test source set has its own application.yaml, which shadows the main one.
        const val BASE = "application.yaml"
        const val MAIN_BASE = "src/main/resources/application.yaml"
    }
}
