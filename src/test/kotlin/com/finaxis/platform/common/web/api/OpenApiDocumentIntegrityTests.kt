package com.finaxis.platform.common.web.api

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.publishedPath
import com.finaxis.platform.common.web.scanRestControllers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import tools.jackson.databind.JsonNode

/**
 * What Redocly's recommended ruleset and Spectral's `oas` ruleset enforce on `GET /v3/api-docs`,
 * held in the Gradle suite so the published contract cannot regress between releases (the
 * procedure and the exemptions are in `docs/development/openapi-lint.md`). Each test names the
 * rule it stands for; none lints style, only what a generated client or a renderer would trip on.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenApiDocumentIntegrityTests(
    @Autowired private val apiJsonCodec: ApiJsonCodec,
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private val handlerMapping: RequestMappingHandlerMapping,
    @Autowired private val mockMvc: MockMvc,
) {
    private lateinit var document: JsonNode
    private lateinit var operations: List<Operation>

    @BeforeAll
    fun fetchDocument() {
        val body =
            mockMvc
                .get("/v3/api-docs")
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        document = apiJsonCodec.mapper.readTree(body)
        val controllers = scanRestControllers().toSet()
        val platformRoutes =
            handlerMapping.handlerMethods
                .filterValues { it.beanType in controllers }
                .keys
                .flatMap { mapping ->
                    mapping.pathPatternsCondition
                        ?.patternValues
                        .orEmpty()
                        .map(
                            ::publishedPath,
                        ).flatMap { path ->
                            mapping.methodsCondition.methods.map { "${it.name.lowercase()} $path" }
                        }
                }.toSet()
        operations =
            document
                .path("paths")
                .properties()
                .flatMap { (path, item) ->
                    HTTP_METHODS.mapNotNull { method ->
                        item.path(method).takeUnless { it.isMissingNode }?.let {
                            Operation(path, method, it)
                        }
                    }
                }.filter { "${it.method} ${it.path}" in platformRoutes }
        assertThat(operations).describedAs("operations read from the document").isNotEmpty
    }

    @Test
    fun `native api versioning leaks no version path parameter into the published paths`() {
        val paths = document.path("paths").propertyNames().toList()

        assertThat(paths).isNotEmpty
        assertThat(paths).noneMatch { it.contains("{version}") }
        assertThat(paths.filter { it.startsWith("/api/") }).allMatch { it.startsWith("/api/v1/") }
        assertThat(operations.flatMap { it.node.path("parameters").toList() })
            .noneMatch { it.path("name").asString() == "version" }
    }

    @Test
    fun `operation ids are present and unique (operation-operationId-unique)`() {
        val ids = operations.map { it.node.path("operationId").asString() }

        assertThat(ids).doesNotContain("")
        assertThat(ids).doesNotHaveDuplicates()
        assertThat(operations).hasSizeGreaterThan(150)
    }

    @Test
    fun `every operation has a summary, a defined tag and bearer security`() {
        val globalTags =
            document
                .path("tags")
                .toList()
                .map { it.path("name").asString() }
                .toSet()

        operations.forEach { operation ->
            assertThat(operation.node.path("summary").asString())
                .describedAs("%s summary", operation)
                .isNotBlank
            val tags =
                operation.node
                    .path("tags")
                    .toList()
                    .map { it.asString() }
            assertThat(tags).describedAs("%s tags", operation).isNotEmpty
            assertThat(tags.filterNot { it in globalTags })
                .describedAs("%s tags missing from the global list", operation)
                .isEmpty()
            assertThat(operation.node.path("security").any { it.has("bearer-key") })
                .describedAs("%s bearer-key security", operation)
                .isTrue
        }
    }

    @Test
    fun `every operation answers the statuses any call may meet (operation-4xx-response)`() {
        operations.forEach { operation ->
            val statuses =
                operation.node
                    .path("responses")
                    .propertyNames()
                    .toSet()
            assertThat(statuses)
                .describedAs("%s responses", operation)
                .contains("401", "403", "429")
            assertThat(statuses.any { it.startsWith("2") }).describedAs("%s 2xx", operation).isTrue
            if (operation.path.contains('{')) {
                assertThat(statuses).describedAs("%s responses", operation).contains("404")
            }
            // A search sent as a POST is a read (`@BodyCarriedRead`): no conflict to answer.
            if (operation.path in BODY_CARRIED_READ_PATHS) {
                assertThat(statuses).describedAs("%s responses", operation).contains("400")
                assertThat(statuses).describedAs("%s responses", operation).doesNotContain("409")
            } else if (operation.method != "get") {
                assertThat(statuses)
                    .describedAs("%s responses", operation)
                    .contains("400", "409", "422")
            }
        }
    }

    @Test
    fun `errors are problem json and no response claims the wildcard media type`() {
        operations.forEach { operation ->
            operation.node.path("responses").properties().forEach { (status, response) ->
                val media = response.path("content").propertyNames().toList()
                assertThat(media)
                    .describedAs("%s %s", operation, status)
                    .doesNotContain("*/*")
                if (status.startsWith("4") || status.startsWith("5")) {
                    assertThat(media)
                        .describedAs("%s %s", operation, status)
                        .isSubsetOf("application/problem+json")
                }
            }
        }
    }

    @Test
    fun `every reference resolves and every shared component is used (no-unused-components)`() {
        val references = mutableSetOf<String>()
        collectReferences(document, references)

        references.forEach { reference ->
            assertThat(resolve(reference).isMissingNode).describedAs(reference).isFalse
        }
        val unused =
            listOf("schemas", "parameters", "headers", "responses")
                .flatMap { kind ->
                    document.path("components").path(kind).propertyNames().map { name ->
                        "#/components/$kind/$name"
                    }
                }.filterNot { it in references }
        assertThat(unused).describedAs("unreferenced components").isEmpty()
    }

    @Test
    fun `response headers are headers, never request parameters`() {
        val parameters =
            document
                .path("components")
                .path("parameters")
                .propertyNames()
                .toSet()

        assertThat(parameters).doesNotContain(
            "RateLimitLimit",
            "RateLimitRemaining",
            "RateLimitReset",
            "RetryAfter",
            "IdempotencyReplayed",
        )
        val resetSchema =
            document
                .path("components")
                .path("headers")
                .path("RateLimitReset")
                .path("schema")
        assertThat(resetSchema.path("type").asString()).isEqualTo("integer")
    }

    @Test
    fun `dates are described as the dd-MM-yyyy wire format and every example fits its schema`() {
        val violations = mutableListOf<String>()
        walkSchemas(document.path("components").path("schemas"), "components.schemas") { at, node ->
            val format = node.path("format")
            assertThat(format.isString && format.asString() == "date")
                .describedAs("%s is format date, but the wire is dd-MM-yyyy", at)
                .isFalse
            val pattern = node.path("pattern")
            val example = node.path("example")
            if (pattern.isString && example.isString &&
                !Regex(pattern.asString()).containsMatchIn(example.asString())
            ) {
                violations += "$at example '${example.asString()}' does not match $pattern"
            }
        }
        assertThat(violations).isEmpty()
        val posting = document.path("components").path("schemas").path("ReverseJournalRequest")
        assertThat(
            posting
                .path("properties")
                .path("posting_date")
                .path("pattern")
                .asString(),
        ).isEqualTo("^\\d{2}-\\d{2}-\\d{4}$")
        val inlineParameters =
            operations.flatMap { op -> op.node.path("parameters").toList() } +
                document
                    .path("components")
                    .path("parameters")
                    .properties()
                    .map { it.value }
        inlineParameters.forEach { parameter ->
            val format = parameter.path("schema").path("format")
            assertThat(format.isString && format.asString() == "date")
                .describedAs("parameter %s is format date", parameter.path("name"))
                .isFalse
        }
    }

    @Test
    fun `no property is typed null alone and no required request property admits null`() {
        val schemas = document.path("components").path("schemas")
        walkSchemas(schemas, "components.schemas") { at, node ->
            val types = node.path("type")
            if (types.isArray) {
                val typeNames: List<String> = types.toList().map { it.asString() }
                assertThat(typeNames).describedAs("%s type", at).isNotEqualTo(listOf("null"))
            }
        }
        for ((name, schema) in schemas.properties()) {
            if (!name.endsWith("Request")) continue
            val mandatory =
                schema
                    .path("required")
                    .toList()
                    .map { it.asString() }
                    .toSet()
            for ((property, definition) in schema.path("properties").properties()) {
                val types = definition.path("type")
                if (property in mandatory && types.isArray) {
                    val typeNames: List<String> = types.toList().map { it.asString() }
                    assertThat(typeNames)
                        .describedAs("%s.%s is required", name, property)
                        .doesNotContain("null")
                }
            }
        }
    }

    @Test
    fun `the info block and the server list render without a fallback`() {
        assertThat(document.path("openapi").asString()).startsWith("3.1")
        assertThat(document.path("info").path("title").asString()).isNotBlank
        assertThat(document.path("info").path("version").asString()).isNotBlank
        assertThat(document.path("servers").size()).isPositive
    }

    private fun collectReferences(
        node: JsonNode,
        into: MutableSet<String>,
    ) {
        if (node.isObject) {
            node.properties().forEach { (key, value) ->
                if (key == "\$ref" && value.isString) {
                    into += value.asString()
                } else {
                    collectReferences(value, into)
                }
            }
        } else if (node.isArray) {
            node.forEach { collectReferences(it, into) }
        }
    }

    private fun resolve(reference: String): JsonNode =
        reference.removePrefix("#/").split('/').fold(document) { node, segment ->
            node.path(segment)
        }

    private fun walkSchemas(
        node: JsonNode,
        at: String,
        visit: (String, JsonNode) -> Unit,
    ) {
        if (node.isObject) {
            visit(at, node)
            node.properties().forEach { (key, value) -> walkSchemas(value, "$at.$key", visit) }
        } else if (node.isArray) {
            node.forEachIndexed { index, value -> walkSchemas(value, "$at[$index]", visit) }
        }
    }

    private data class Operation(
        val path: String,
        val method: String,
        val node: JsonNode,
    ) {
        override fun toString(): String = "${method.uppercase()} $path"
    }

    private companion object {
        val HTTP_METHODS = listOf("get", "post", "put", "patch", "delete")
        val BODY_CARRIED_READ_PATHS = setOf("/api/v1/members/search")
    }
}
