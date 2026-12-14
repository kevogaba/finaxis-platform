package com.finaxis.platform.common.web.api

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The shared-contract customizer on a hand-built document, with no Spring context. */
class OpenApiSharedContractConfigurationTests {
    private val problemRef = "#/components/schemas/ApiProblem"

    private fun customise(
        get: Operation = Operation().responses(ApiResponses().addApiResponse("200", ok())),
        post: Operation = Operation().responses(ApiResponses().addApiResponse("201", ok())),
        schemas: Map<String, Schema<*>> = emptyMap(),
    ): OpenAPI {
        val openApi =
            OpenAPI().paths(
                io.swagger.v3.oas.models.Paths().addPathItem(
                    "/items/{id}",
                    PathItem().get(get).post(post),
                ),
            )
        openApi.components =
            io.swagger.v3.oas.models
                .Components()
        schemas.forEach { (name, schema) -> openApi.components.addSchemas(name, schema) }
        OpenApiSharedContractConfiguration().sharedContractOpenApiCustomizer().customise(openApi)
        return openApi
    }

    private fun ok() =
        ApiResponse().description("ok").content(
            Content().addMediaType("application/json", MediaType().schema(Schema<Any>())),
        )

    private fun Parameter.refOrName() = `$ref` ?: name

    @Test
    fun `an inline Idempotency-Key becomes the shared reference and a missing one is added`() {
        val inline = Parameter().name("Idempotency-Key").`in`("header").description("inline")
        val openApi =
            customise(
                post = Operation().parameters(mutableListOf(inline)).responses(ApiResponses()),
            )
        val item = openApi.paths["/items/{id}"]!!

        assertThat(item.post.parameters.map { it.refOrName() })
            .contains("#/components/parameters/IdempotencyKey")
            .doesNotContain("Idempotency-Key")
        assertThat(item.get.parameters.map { it.refOrName() })
            .doesNotContain("#/components/parameters/IdempotencyKey")
        assertThat(item.get.parameters.map { it.refOrName() })
            .contains("#/components/parameters/RequestId", "#/components/parameters/CorrelationId")
    }

    @Test
    fun `a response the route already declares is never overwritten`() {
        val own = ApiResponse().description("route specific 404")
        val openApi =
            customise(get = Operation().responses(ApiResponses().addApiResponse("404", own)))
        val responses = openApi.paths["/items/{id}"]!!.get.responses

        assertThat(responses["404"]).isSameAs(own)
        assertThat(responses["404"]!!.description).isEqualTo("route specific 404")
        assertThat(responses.keys).contains("401", "403", "429")
    }

    @Test
    fun `a read gets no conflict or unprocessable response and a mutation does`() {
        val item = customise().paths["/items/{id}"]!!

        assertThat(item.get.responses.keys).doesNotContain("409", "422")
        assertThat(item.post.responses.keys).contains("409", "422", "400", "404")
        assertThat(
            item.post.responses["429"]!!
                .headers.keys,
        ).contains("Retry-After")
        assertThat(
            item.get.responses.values
                .flatMap { it.headers.orEmpty().keys },
        ).doesNotContain("Idempotency-Replayed", "Idempotency-Key")
    }

    @Test
    fun `an error body moves to problem json and any other body keeps its media type`() {
        val problem =
            ApiResponse().content(
                Content().addMediaType(
                    "application/json",
                    MediaType().schema(Schema<Any>().`$ref`(problemRef)),
                ),
            )
        val openApi =
            customise(
                get =
                    Operation().responses(
                        ApiResponses()
                            .addApiResponse("400", problem)
                            .addApiResponse("200", ok()),
                    ),
            )
        val responses = openApi.paths["/items/{id}"]!!.get.responses

        assertThat(responses["400"]!!.content.keys).containsExactly("application/problem+json")
        assertThat(responses["200"]!!.content.keys).containsExactly("application/json")
        assertThat(responses["401"]!!.content.keys).containsExactly("application/problem+json")
    }

    @Test
    fun `null is stripped only from required properties of a request schema`() {
        val request =
            Schema<Any>()
                .addProperty("must", Schema<Any>().types(linkedSetOf("string", "null")))
                .addProperty("may", Schema<Any>().types(linkedSetOf("string", "null")))
                .required(listOf("must"))
        val response =
            Schema<Any>()
                .addProperty("must", Schema<Any>().types(linkedSetOf("string", "null")))
                .required(listOf("must"))
        val schemas =
            customise(
                schemas =
                    mapOf(
                        "ThingRequest" to request,
                        "ThingResponse" to response,
                    ),
            ).components.schemas

        assertThat(schemas["ThingRequest"]!!.properties["must"]!!.types).containsExactly("string")
        assertThat(schemas["ThingRequest"]!!.properties["may"]!!.types)
            .containsExactlyInAnyOrder("string", "null")
        assertThat(schemas["ThingResponse"]!!.properties["must"]!!.types)
            .containsExactlyInAnyOrder("string", "null")
    }
}
