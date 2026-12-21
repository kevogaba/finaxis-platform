package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode

/**
 * Proves the published OpenAPI document lists the exchange-rate list filters as individual query
 * parameters, not as one required object parameter named `filters` (springdoc publishes a
 * `@ModelAttribute` as one object).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ExchangeRateListOpenApiTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
    ) {
        private val document: JsonNode by lazy {
            val body =
                mockMvc
                    .get("/v3/api-docs")
                    .andReturn()
                    .response.contentAsString
            apiJsonCodec.mapper.readTree(body)
        }

        @Test
        fun `the exchange-rate list publishes each filter as an optional query parameter`() {
            val parameters = listParameters()
            val names = parameters.map { it.path("name").asString() }

            assertThat(names).contains(*EXPECTED_FILTERS.toTypedArray())
            EXPECTED_FILTERS.forEach { name ->
                val parameter = parameters.single { it.path("name").asString() == name }
                assertThat(parameter.path("in").asString()).describedAs(name).isEqualTo("query")
                assertThat(parameter.path("required").asBoolean(false))
                    .describedAs("$name is optional")
                    .isFalse()
            }
        }

        @Test
        fun `no operation publishes a parameter named filters`() {
            val names = mutableListOf<String>()
            document.path("paths").forEach { pathItem ->
                pathItem.forEach { operation ->
                    operation.path("parameters").forEach { names += it.path("name").asString() }
                }
            }

            assertThat(names).doesNotContain("filters")
        }

        private fun listParameters(): List<JsonNode> =
            document
                .path("paths")
                .path(LIST_PATH)
                .path("get")
                .path("parameters")
                .toList()

        private companion object {
            const val LIST_PATH = "/api/v1/accounting/exchange-rates"
            val EXPECTED_FILTERS = listOf("currency_code", "rate_type", "status", "from", "to")
        }
    }
