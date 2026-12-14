package com.finaxis.platform.common.web.api

import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.headers.Header
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import org.springdoc.core.customizers.OperationCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Publishes the conditional-request contract of the routes that opt in with [ConditionalGet] or
 * [ConditionalWrite], and of no other route, so an `ETag` arriving later is documented by the
 * change that adds it and is no surprise to a client.
 *
 * An [OperationCustomizer] because the decision is per handler method, which neither a property
 * nor the document-wide `OpenApiCustomizer` in [OpenApiSharedContractConfiguration] can see; it is
 * registered in `docs/development/configuration-properties.md`. The error bodies of `412` and
 * `428` are left empty here: the shared customizer gives every error its problem document.
 */
@Configuration(proxyBeanMethods = false)
class ConditionalRequestOpenApiConfiguration {
    /** Adds `If-None-Match`, `ETag` and `304`, or `If-Match`, `412` and `428`, where marked. */
    @Bean
    fun conditionalRequestOperationCustomizer(): OperationCustomizer =
        OperationCustomizer { operation, handlerMethod ->
            if (handlerMethod.hasMethodAnnotation(ConditionalGet::class.java)) {
                operation.conditionalGet()
            }
            handlerMethod.getMethodAnnotation(ConditionalWrite::class.java)?.let {
                operation.conditionalWrite(it.required)
            }
            operation
        }

    private fun Operation.conditionalGet() {
        addParametersItem(
            headerParameter(
                IF_NONE_MATCH,
                "An `ETag` the client holds; the answer is `304` while it is still current.",
                required = false,
            ),
        )
        val all = responses ?: ApiResponses().also { responses = it }
        all.entries
            .filter { it.key.startsWith("2") }
            .forEach { (_, response) ->
                response.addHeaderObject(
                    ETAG,
                    Header()
                        .description("Entity tag of this representation.")
                        .schema(StringSchema()),
                )
            }
        if (all[NOT_MODIFIED] == null) {
            all.addApiResponse(
                NOT_MODIFIED,
                ApiResponse()
                    .description("Not modified: the `ETag` in `If-None-Match` is current; no body")
                    .addHeaderObject(
                        ETAG,
                        Header()
                            .description("Entity tag of the current representation.")
                            .schema(StringSchema()),
                    ),
            )
        }
    }

    private fun Operation.conditionalWrite(required: Boolean) {
        addParametersItem(
            headerParameter(
                IF_MATCH,
                "The `ETag` the change is based on; a different current `ETag` is a `412`.",
                required = required,
            ),
        )
        val all = responses ?: ApiResponses().also { responses = it }
        if (all[PRECONDITION_FAILED] == null) {
            all.addApiResponse(
                PRECONDITION_FAILED,
                ApiResponse().description("The resource changed since the `ETag` in `If-Match`"),
            )
        }
        if (required && all[PRECONDITION_REQUIRED] == null) {
            all.addApiResponse(
                PRECONDITION_REQUIRED,
                ApiResponse().description("`If-Match` is required and was not sent"),
            )
        }
    }

    private fun headerParameter(
        name: String,
        description: String,
        required: Boolean,
    ): Parameter =
        Parameter()
            .name(name)
            .`in`("header")
            .required(required)
            .description(description)
            .schema(StringSchema())

    private companion object {
        const val IF_NONE_MATCH = "If-None-Match"
        const val IF_MATCH = "If-Match"
        const val ETAG = "ETag"
        const val NOT_MODIFIED = "304"
        const val PRECONDITION_FAILED = "412"
        const val PRECONDITION_REQUIRED = "428"
    }
}
