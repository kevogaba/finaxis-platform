package com.finaxis.platform.common.web.api

import com.finaxis.platform.PostgresTestConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode

/**
 * The published error contract over the whole `/v3/api-docs` document, after every controller was
 * stripped of its own copies: the shared customizer is the one place an error's body, media type
 * and shape-dependent statuses come from (`docs/development/openapi-error-responses.md`).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenApiErrorResponsesIntegrationTests(
    @Autowired private val apiJsonCodec: ApiJsonCodec,
    @Autowired private val mockMvc: MockMvc,
) {
    private lateinit var operations: List<Operation>

    private data class Operation(
        val path: String,
        val method: String,
        val node: JsonNode,
    ) {
        val label get() = "$method $path"
        val responses: Map<String, JsonNode>
            get() = node.path("responses").properties().associate { it.key to it.value }
    }

    @BeforeAll
    fun fetchDocument() {
        val body =
            mockMvc
                .get("/v3/api-docs")
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        operations =
            apiJsonCodec.mapper
                .readTree(body)
                .path("paths")
                .properties()
                .flatMap { (path, item) ->
                    METHODS.mapNotNull { method ->
                        item.path(method).takeUnless { it.isMissingNode }?.let {
                            Operation(path, method, it)
                        }
                    }
                }
        assertThat(operations).isNotEmpty
    }

    @Test
    fun `every operation answers a problem 500`() {
        assertThat(operations.filter { "500" !in it.responses.keys }.map { it.label }).isEmpty()
    }

    @Test
    fun `every error response of every operation is the problem document`() {
        val wrong =
            operations.flatMap { operation ->
                operation.responses
                    .filterKeys { it.first() in '4'..'5' }
                    .filterNot { (_, response) -> isProblem(response) }
                    .map { (status, _) -> "${operation.label} $status" }
            }

        assertThat(wrong)
            .describedAs("error responses that are not application/problem+json")
            .isEmpty()
    }

    @Test
    fun `a too-large or wrong-type body is documented exactly where there is a body`() {
        val mismatched =
            operations.filter { operation ->
                val hasBody = !operation.node.path("requestBody").isMissingNode
                val statuses = operation.responses.keys
                val documented = "413" in statuses && "415" in statuses
                val neither = "413" !in statuses && "415" !in statuses
                if (hasBody) !documented else !neither
            }

        assertThat(mismatched.map { it.label }).isEmpty()
    }

    @Test
    fun `no redirect, conditional or gateway status is published before anything emits one`() {
        val statuses = operations.flatMap { it.responses.keys }.toSet()

        val unemitted = setOf("412", "428", "503", "504")
        assertThat(statuses.filter { it.startsWith("3") || it in unemitted })
            .describedAs("add the opt-in marker or the emitting code first")
            .isEmpty()
    }

    private fun isProblem(response: JsonNode): Boolean {
        val content = response.path("content")
        return content.propertyNames().toList() == listOf("application/problem+json") &&
            content
                .path("application/problem+json")
                .path("schema")
                .path("\$ref")
                .asString() == "#/components/schemas/ApiProblem"
    }

    private companion object {
        val METHODS = listOf("get", "put", "post", "delete", "patch")
    }
}
