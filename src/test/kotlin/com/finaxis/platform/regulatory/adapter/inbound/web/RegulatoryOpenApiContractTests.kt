package com.finaxis.platform.regulatory.adapter.inbound.web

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
 * Proves the published OpenAPI document describes the regulatory REST surface (#513, ADR 0060):
 * every route of the route table is published under `/api/v1` with its method, every mutation
 * documents the `Idempotency-Key` header, no regulatory operation restates a shared 401, 403 or
 * 500,
 * every author and checker route documents its 403 with a description and no content of its own,
 * the parameter value is a free-form JSON value, and a proposed version caps its parameters at 100.
 *
 * The shared error texts are read from a foundation route (`POST /api/v1/tenant/roles`), so the
 * comparison is with what the customizer really publishes, not with a copy of its text.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class RegulatoryOpenApiContractTests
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
        private val schemas: JsonNode get() = document.path("components").path("schemas")

        @Test
        fun `every regulatory path is published under v1 with its method`() {
            val unpublished =
                OPERATIONS.filter { (path, method) -> operation(path, method).isMissingNode }

            assertThat(unpublished).describedAs("unpublished regulatory operations").isEmpty()
        }

        @Test
        fun `each mutation documents the Idempotency-Key header`() {
            val undocumented =
                OPERATIONS
                    .filter { (_, method) -> method in MUTATION_METHODS }
                    .filterNot { (path, method) -> hasIdempotencyKey(operation(path, method)) }

            assertThat(undocumented).describedAs("mutations without the header").isEmpty()
        }

        @Test
        fun `no regulatory operation restates the shared 401, 403 or 500`() {
            val restated =
                OPERATIONS.flatMap { (path, method) ->
                    SHARED_STATUSES.mapNotNull { status ->
                        val response = operation(path, method).path("responses").path(status)
                        if (response.isMissingNode || !restatesShared(response, status)) {
                            null
                        } else {
                            "$method $path $status"
                        }
                    }
                }

            assertThat(restated).describedAs("restated shared errors").isEmpty()
            // The comparison is meaningful only when the foundation route publishes the content.
            SHARED_STATUSES.forEach { status ->
                assertThat(sharedResponse(status).path("content").isMissingNode)
                    .describedAs("shared %s content", status)
                    .isFalse()
            }
        }

        @Test
        fun `every author and checker route documents its 403 with a description and no content`() {
            val offenders =
                AUTHOR_AND_CHECKER_ROUTES.mapNotNull { (path, method) ->
                    val forbidden = operation(path, method).path("responses").path("403")
                    val described = forbidden.path("description").asString().isNotBlank()
                    val sharedContent = sharedResponse("403").path("content")
                    if (described && forbidden.path("content") == sharedContent) {
                        null
                    } else {
                        "$method $path"
                    }
                }

            assertThat(offenders).describedAs("author and checker 403 routes").isEmpty()
        }

        @Test
        fun `the parameter value schema is free form`() {
            val value = schemas.path("RegulatoryParameterResponse").path("properties").path("value")

            assertThat(value.isMissingNode)
                .describedAs("RegulatoryParameterResponse.value")
                .isFalse()
            assertThat(value.path("properties").isMissingNode)
                .describedAs("RegulatoryParameterResponse.value declares properties")
                .isTrue()
        }

        @Test
        fun `the propose request caps parameters at 100`() {
            val parameters =
                schemas
                    .path("ProposePackVersionRequest")
                    .path("properties")
                    .path("parameters")

            assertThat(parameters.path("maxItems").asInt()).isEqualTo(MAX_PARAMETERS)
        }

        /** The operation of [path] and [method] in the document, or a missing node. */
        private fun operation(
            path: String,
            method: String,
        ): JsonNode = document.path("paths").path(path).path(method)

        /** The shared response for [status], read from the foundation route. */
        private fun sharedResponse(status: String): JsonNode =
            operation(FOUNDATION_PATH, FOUNDATION_METHOD).path("responses").path(status)

        /**
         * Whether [operation] declares the `Idempotency-Key` header as a parameter, directly or
         * through the shared component the customizer references.
         */
        private fun hasIdempotencyKey(operation: JsonNode): Boolean =
            operation.path("parameters").any { declared ->
                val parameter = resolveParameter(declared)
                parameter.path("name").asString() == IDEMPOTENCY_KEY &&
                    parameter.path("in").asString() == "header"
            }

        /** The component [parameter] references, or [parameter] itself when it is inline. */
        private fun resolveParameter(parameter: JsonNode): JsonNode {
            val reference = parameter.path("\$ref").asString()
            if (!reference.startsWith(PARAMETER_REF_PREFIX)) return parameter
            return document
                .path("components")
                .path("parameters")
                .path(reference.removePrefix(PARAMETER_REF_PREFIX))
        }

        /**
         * Whether [response] restates a shared error: a 401 or a 500 with other text than the
         * customizer's, or any 401, 403 or 500 whose content is not the shared problem content.
         * A 403 may carry its own description; its content must still be the shared one.
         */
        private fun restatesShared(
            response: JsonNode,
            status: String,
        ): Boolean {
            val shared = sharedResponse(status)
            if (response.path("content") != shared.path("content")) return true
            return status != "403" && response.path("description") != shared.path("description")
        }

        private companion object {
            const val V1 = "/api/v1"
            const val PACKS = "$V1/platform/regulatory-packs"
            const val BINDINGS = "$V1/platform/tenants/{tenant_id}/regulatory-bindings"
            const val VERSION = "$PACKS/{pack_id}/versions/{version_id}"
            const val BINDING = "$BINDINGS/{binding_id}"
            const val IDEMPOTENCY_KEY = "Idempotency-Key"
            const val PARAMETER_REF_PREFIX = "#/components/parameters/"
            const val FOUNDATION_PATH = "$V1/tenant/roles"
            const val FOUNDATION_METHOD = "post"
            const val MAX_PARAMETERS = 100
            val MUTATION_METHODS = setOf("post", "patch")
            val SHARED_STATUSES = listOf("401", "403", "500")

            /** The eighteen routes of the route table, by published path and method. */
            val OPERATIONS: List<Pair<String, String>> =
                listOf(
                    PACKS to "get",
                    "$PACKS/{pack_id}" to "get",
                    "$PACKS/{pack_id}/versions" to "get",
                    VERSION to "get",
                    "$VERSION/diff" to "get",
                    "$PACKS/{pack_id}/versions" to "post",
                    VERSION to "patch",
                    "$VERSION/submit" to "post",
                    "$VERSION/withdraw" to "post",
                    "$VERSION/return" to "post",
                    "$VERSION/reject" to "post",
                    "$VERSION/approve" to "post",
                    BINDINGS to "get",
                    BINDING to "get",
                    BINDINGS to "post",
                    "$BINDING/approve" to "post",
                    "$BINDING/reject" to "post",
                    "$V1/tenant/regulatory-profile" to "get",
                )

            /** The version authors (amend, submit, withdraw) and the checkers' decisions. */
            val AUTHOR_AND_CHECKER_ROUTES: List<Pair<String, String>> =
                listOf(
                    VERSION to "patch",
                    "$VERSION/submit" to "post",
                    "$VERSION/withdraw" to "post",
                    "$VERSION/return" to "post",
                    "$VERSION/reject" to "post",
                    "$VERSION/approve" to "post",
                    "$BINDING/approve" to "post",
                    "$BINDING/reject" to "post",
                )
        }
    }
