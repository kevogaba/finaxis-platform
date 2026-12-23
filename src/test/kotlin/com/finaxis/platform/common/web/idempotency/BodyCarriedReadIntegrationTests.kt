package com.finaxis.platform.common.web.idempotency

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import org.assertj.core.api.Assertions.assertThat
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private const val SEARCH_PATTERN = "/api/{version}/tenant/test-body-carried-search"
private const val SEARCH_PATH = "/api/v1/tenant/test-body-carried-search"

@Import(PostgresTestConfiguration::class, BodyCarriedReadIntegrationTests.SearchRoute::class)
@SpringBootTest
@AutoConfigureMockMvc
class BodyCarriedReadIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val apiJsonCodec: ApiJsonCodec,
    @Autowired private val dsl: DSLContext,
) {
    @Test
    fun `a body-carried read keeps no idempotency record and no response body, and is limited`() {
        val key = UUID.randomUUID()
        val before = dsl.fetchCount(API_IDEMPOTENCY_RECORD)

        val calls = (1..2).map { search(key) }

        assertThat(dsl.fetchCount(API_IDEMPOTENCY_RECORD)).isEqualTo(before)
        assertThat(calls.map { it.status }).containsOnly(200)
        assertThat(calls.map { it.contentAsString }.distinct()).hasSize(2)
        assertThat(calls.map { it.getHeader("Idempotency-Replayed") }).containsOnlyNulls()
        assertThat(calls.map { it.getHeader("RateLimit-Limit") }).doesNotContainNull()
    }

    @Test
    fun `the published contract shows it as a read`() {
        val body =
            mockMvc
                .get("/v3/api-docs")
                .andReturn()
                .response
                .contentAsString
        val operation =
            apiJsonCodec.mapper
                .readTree(body)
                .path("paths")
                .path("${ApiPaths.API_V1}/tenant/test-body-carried-search")
                .path("post")
        val parameters = operation.path("parameters").toList().map { it.toString() }
        val success = operation.path("responses").path("200").path("headers")

        assertThat(operation.isMissingNode).isFalse
        assertThat(parameters).noneMatch { it.contains("Idempotency") }
        assertThat(operation.path("responses").propertyNames())
            .contains("400", "401", "403", "429")
            .doesNotContain("409", "422")
        assertThat(success.propertyNames())
            .contains("RateLimit-Limit")
            .doesNotContain("Idempotency-Key", "Idempotency-Replayed")
        assertThat(operation.has("x-body-carried-read")).isFalse
    }

    private fun search(key: UUID) =
        mockMvc
            .post(SEARCH_PATH) {
                with(jwt().jwt { it.subject("11111111-1111-1111-1111-111111111111") })
                header("Idempotency-Key", key)
                contentType = MediaType.APPLICATION_JSON
                content = """{"term":"x"}"""
            }.andReturn()
            .response

    /** A test-only route: no production route is a body-carried read yet. */
    @TestConfiguration(proxyBeanMethods = false)
    class SearchRoute {
        @RestController
        class Controller {
            private val calls = AtomicInteger()

            @PostMapping(SEARCH_PATTERN, version = ApiPaths.VERSION)
            @BodyCarriedRead
            fun search(
                @RequestBody criteria: Criteria,
            ) = Matches(criteria.term, calls.incrementAndGet())
        }
    }

    data class Criteria(
        val term: String,
    )

    data class Matches(
        val term: String,
        val call: Int,
    )
}
