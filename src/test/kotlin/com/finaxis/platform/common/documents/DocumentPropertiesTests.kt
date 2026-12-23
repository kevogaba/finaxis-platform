package com.finaxis.platform.common.documents

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration

/** `finaxis.documents.*`: local defaults, and no default for the store in `production` (#535). */
class DocumentPropertiesTests {
    @Test
    fun `the shared profile names the local store`() {
        context(BASE).use {
            val properties = it.getBean(DocumentProperties::class.java)
            assertThat(properties.endpoint).isEqualTo("http://localhost:8333")
            assertThat(properties.pathStyle).isTrue()
            assertThat(properties.checksumMode).isEqualTo(DocumentChecksumMode.WHEN_REQUIRED)
            assertThat(properties.maxConcurrentUploads).isEqualTo(4)
        }
    }

    @Test
    fun `production starts with every variable set`() {
        context(PRODUCTION, *SUPPLIED.map { (name, value) -> "$name=$value" }.toTypedArray())
            .use { assertThat(it.getBean(DocumentProperties::class.java).bucket).isEqualTo("docs") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["ENDPOINT", "REGION", "BUCKET", "ACCESS_KEY", "SECRET_KEY"])
    fun `production refuses a missing variable`(missing: String) {
        val supplied = SUPPLIED - "FINAXIS_DOCUMENTS_$missing"

        val failure =
            assertThrows<Exception> {
                context(
                    PRODUCTION,
                    *supplied.map { (name, value) -> "$name=$value" }.toTypedArray(),
                ).use { }
            }

        val field = missing.lowercase().replace('_', '-')
        assertThat(
            generateSequence<Throwable>(failure) { it.cause }.map { it.message.orEmpty() }.toList(),
        ).anyMatch { "finaxis.documents.$field must be configured" in it }
    }

    @Test
    fun `toString never shows the credentials`() {
        val text =
            DocumentProperties("https://s3.example", "r", "b", "the-access", "the-secret")
                .toString()

        assertThat(text).doesNotContain("the-access", "the-secret")
    }

    private fun context(
        locations: String,
        vararg properties: String,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DocumentPropertiesTestApplication::class.java)
            .apply { if (locations == PRODUCTION) profiles("production") }
            .web(WebApplicationType.NONE)
            .run(
                "--spring.config.location=$locations",
                *properties.map { "--$it" }.toTypedArray(),
            )

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DocumentProperties::class)
    private class DocumentPropertiesTestApplication

    private companion object {
        const val BASE = "optional:file:src/main/resources/application.yaml"
        const val PRODUCTION =
            "$BASE,optional:file:src/main/resources/application-production.yaml"
        val SUPPLIED =
            mapOf(
                "FINAXIS_DOCUMENTS_ENDPOINT" to "https://s3.example",
                "FINAXIS_DOCUMENTS_REGION" to "eu-west-1",
                "FINAXIS_DOCUMENTS_BUCKET" to "docs",
                "FINAXIS_DOCUMENTS_ACCESS_KEY" to "access",
                "FINAXIS_DOCUMENTS_SECRET_KEY" to "secret",
            )
    }
}
