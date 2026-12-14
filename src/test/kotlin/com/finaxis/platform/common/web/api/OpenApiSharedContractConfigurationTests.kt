package com.finaxis.platform.common.web.api

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.parameters.RequestBody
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

    @Test
    fun `every operation gets a problem 500 and no route declares it`() {
        val item = customise().paths["/items/{id}"]!!

        listOf(item.get, item.post).forEach { operation ->
            val response = operation.responses["500"]!!
            assertThat(
                response.description,
            ).isEqualTo(SharedErrorDescriptions.INTERNAL_SERVER_ERROR)
            assertThat(response.content.keys).containsExactly("application/problem+json")
            assertThat(response.content["application/problem+json"]!!.schema.`$ref`)
                .isEqualTo(problemRef)
        }
    }

    @Test
    fun `a body that is too large or of another type is documented only where there is a body`() {
        val withBody =
            Operation()
                .requestBody(RequestBody().content(Content()))
                .responses(ApiResponses().addApiResponse("201", ok()))
        val item = customise(post = withBody).paths["/items/{id}"]!!

        assertThat(item.post.responses.keys).contains("413", "415")
        assertThat(item.get.responses.keys).doesNotContain("413", "415")
        assertThat(
            customise()
                .paths["/items/{id}"]!!
                .post.responses.keys,
        ).describedAs("a mutation with no request body")
            .doesNotContain("413", "415")
    }

    @Test
    fun `a route states why and the shared customizer supplies the problem body`() {
        val bare = ApiResponse().description("Account code already in use")
        val openApi =
            customise(post = Operation().responses(ApiResponses().addApiResponse("409", bare)))
        val response = openApi.paths["/items/{id}"]!!.post.responses["409"]!!

        assertThat(response.description).isEqualTo("Account code already in use")
        assertThat(response.content.keys).containsExactly("application/problem+json")
        assertThat(response.content["application/problem+json"]!!.schema.`$ref`)
            .isEqualTo(problemRef)
    }

    @Test
    fun `an error with the route's resource body is set to the problem document`() {
        // What springdoc does to a bare `@ApiResponse` on a route that returns a resource.
        val filled =
            ApiResponse().description("Setting not found").content(
                Content().addMediaType(
                    "application/json",
                    MediaType().schema(Schema<Any>().`$ref`("#/components/schemas/Thing")),
                ),
            )
        val openApi =
            customise(get = Operation().responses(ApiResponses().addApiResponse("404", filled)))
        val response = openApi.paths["/items/{id}"]!!.get.responses["404"]!!

        assertThat(response.description).isEqualTo("Setting not found")
        assertThat(response.content.keys).containsExactly("application/problem+json")
        assertThat(response.content["application/problem+json"]!!.schema.`$ref`)
            .isEqualTo(problemRef)
    }

    @Test
    fun `a success response keeps its own content and no redirect or gateway status is invented`() {
        val responses = customise().paths["/items/{id}"]!!.get.responses

        assertThat(responses["200"]!!.content.keys).containsExactly("application/json")
        assertThat(responses.keys.filter { it.startsWith("3") || it in setOf("503", "504") })
            .describedAs("nothing emits a 3xx, 503 or 504, so none is published")
            .isEmpty()
    }
}
