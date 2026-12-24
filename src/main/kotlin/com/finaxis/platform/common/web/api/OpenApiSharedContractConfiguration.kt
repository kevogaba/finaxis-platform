package com.finaxis.platform.common.web.api

import com.finaxis.platform.common.web.idempotency.BodyCarriedRead
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.PathItem
import io.swagger.v3.oas.models.headers.Header
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springdoc.core.customizers.OperationCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Publishes what every `/api/v1` response and request shares, so that no route restates it and
 * none can forget it: the correlation headers and `Idempotency-Key`, the `401`, `403`, `429`,
 * `500` and `503` every call may meet and the `400`, `404`, `409`, `413`, `415` and `422` that
 * depend on the route's shape, the response headers the platform really sets, and the
 * problem media type and
 * schema of every error body. A route declares an error only to say what is its own, and without
 * a body. Conditional requests (`304`, `412`, `428`) are opt-in: see [ConditionalGet].
 * A [BodyCarriedRead] `POST` is published as a read.
 * No `504` is published because nothing emits one; add it with the code that does.
 *
 * Properties first: `springdoc.default-produces-media-type` (set in `application.yaml`) replaces
 * the wildcard media type, and `springdoc.override-with-generic-response` was considered and is
 * not used, because it applies the `@ApiResponse` of `@ExceptionHandler` methods and the
 * statuses here depend on each route (a `404` only where there is a path parameter, a `409` and
 * `422` only on a mutation) and carry response headers, which it cannot express. No property adds
 * a header or a parameter to every operation, so a custom [OpenApiCustomizer] remains; it is
 * registered in `docs/development/configuration-properties.md`.
 */
@Configuration(proxyBeanMethods = false)
class OpenApiSharedContractConfiguration {
    /**
     * Marks a [BodyCarriedRead] operation for [sharedContractOpenApiCustomizer], which sees no
     * handler method. The marker is removed there and never published.
     */
    @Bean
    fun bodyCarriedReadOperationCustomizer(): OperationCustomizer =
        OperationCustomizer { operation, handlerMethod ->
            if (handlerMethod.hasMethodAnnotation(BodyCarriedRead::class.java)) {
                operation.addExtension(BODY_CARRIED_READ, true)
            }
            operation
        }

    /** Completes every operation with the shared parameters, responses and media types. */
    @Bean
    fun sharedContractOpenApiCustomizer(): OpenApiCustomizer =
        OpenApiCustomizer { openApi ->
            val components = openApi.components ?: Components().also { openApi.components = it }
            sharedHeaders().forEach { (name, header) -> components.addHeaders(name, header) }
            components.schemas
                .orEmpty()
                .filterKeys { it.endsWith(REQUEST_SUFFIX) }
                .values
                .forEach { it.requiredPropertiesAreNotNull() }
            openApi.operations().forEach { (path, method, operation) ->
                val bodyCarriedRead = operation.extensions?.remove(BODY_CARRIED_READ) == true
                val mutation = method != PathItem.HttpMethod.GET && !bodyCarriedRead
                operation.addSharedParameters(mutation)
                operation.addSharedResponses(mutation, path)
                operation.useProblemMediaType()
            }
        }

    private fun OpenAPI.operations(): List<Triple<String, PathItem.HttpMethod, Operation>> =
        paths
            .orEmpty()
            .flatMap { (path, item) ->
                item.readOperationsMap().map { Triple(path, it.key, it.value) }
            }

    private fun Operation.addSharedParameters(mutation: Boolean) {
        val list = parameters ?: mutableListOf<Parameter>().also { parameters = it }
        SHARED_REQUEST_PARAMETERS.forEach { ref ->
            if (list.none { it.`$ref` == ref }) list.add(Parameter().`$ref`(ref))
        }
        if (mutation) {
            val position =
                list.indexOfFirst { it.name == IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER }
            val reference = Parameter().`$ref`(IDEMPOTENCY_KEY_REF)
            if (position >= 0) list[position] = reference else list.add(reference)
        }
    }

    private fun Operation.addSharedResponses(
        mutation: Boolean,
        path: String,
    ) {
        val all = responses ?: ApiResponses().also { responses = it }
        listOfNotNull(
            UNAUTHENTICATED to SharedErrorDescriptions.UNAUTHENTICATED,
            FORBIDDEN to SharedErrorDescriptions.FORBIDDEN,
            (BAD_REQUEST to SharedErrorDescriptions.INVALID_REQUEST)
                .takeIf { mutation || hasRequestInput() },
            (NOT_FOUND to SharedErrorDescriptions.NOT_FOUND).takeIf { path.contains('{') },
            (CONFLICT to SharedErrorDescriptions.CONFLICT).takeIf { mutation },
            (UNPROCESSABLE to SharedErrorDescriptions.UNPROCESSABLE).takeIf { mutation },
            (UNSUPPORTED_MEDIA_TYPE to SharedErrorDescriptions.UNSUPPORTED_MEDIA_TYPE)
                .takeIf { requestBody != null },
            (CONTENT_TOO_LARGE to SharedErrorDescriptions.CONTENT_TOO_LARGE)
                .takeIf { requestBody != null },
            TOO_MANY_REQUESTS to SharedErrorDescriptions.TOO_MANY_REQUESTS,
            INTERNAL_SERVER_ERROR to SharedErrorDescriptions.INTERNAL_SERVER_ERROR,
            SERVICE_UNAVAILABLE to SharedErrorDescriptions.SERVICE_UNAVAILABLE,
        ).forEach { (status, description) ->
            if (all[status] == null) all.addApiResponse(status, problem(description))
        }
        // A route states only what is its own (say, why a 409): the body of every error is the
        // same problem document. A route that left `content` out does not leave it empty, either:
        // springdoc fills a response that names no content with the handler's return type, so a
        // bare 404 would be published as returning the route's own resource. Every error is
        // therefore set to the problem document here, whatever it carries when it arrives.
        all.filterKeys(::isError).values.forEach { response ->
            if (!response.isProblem()) response.content = problemContent()
        }
        all.forEach { (status, response) -> response.addSharedHeaders(status, mutation) }
    }

    private fun ApiResponse.addSharedHeaders(
        status: String,
        mutation: Boolean,
    ) {
        val success = status.startsWith("2")
        addHeader("X-Request-Id", REQUEST_ID_HEADER_REF)
        if (mutation) addHeader(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, KEY_ECHO_REF)
        if (success || status == TOO_MANY_REQUESTS) {
            RATE_LIMIT_HEADERS.forEach { (name, ref) -> addHeader(name, ref) }
        }
        if (status == TOO_MANY_REQUESTS || status == SERVICE_UNAVAILABLE) {
            addHeader("Retry-After", RETRY_AFTER_REF)
        }
        if (success && mutation) {
            addHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER, REPLAYED_REF)
        }
    }

    /**
     * An error body is `application/problem+json`; `springdoc.default-produces-media-type` can
     * only name one type for every response, so the problem schema's media type is set here.
     */
    private fun Operation.useProblemMediaType() {
        responses?.values?.forEach { response ->
            val content = response.content ?: return@forEach
            val json = content[APPLICATION_JSON] ?: return@forEach
            if (json.schema?.`$ref` != PROBLEM_SCHEMA_REF) return@forEach
            val rewritten = Content()
            content.forEach { (type, media) ->
                rewritten.addMediaType(if (type == APPLICATION_JSON) PROBLEM_JSON else type, media)
            }
            response.content = rewritten
        }
    }

    private fun Operation.hasRequestInput(): Boolean =
        requestBody != null || parameters.orEmpty().any { it.`in` != "header" && it.`$ref` == null }

    /**
     * Kotlin's nullable types publish a validated, required request property as `["string",
     * "null"]`, though `@NotNull`, `@NotBlank` and `@NotEmpty` (what made it required) reject
     * null. A generated client would offer null for a field the API answers 400 to.
     */
    private fun Schema<*>.requiredPropertiesAreNotNull() {
        val mandatory = required.orEmpty().toSet()
        properties?.forEach { (name, property) ->
            val types = property.types
            if (name in mandatory && types.admitsNullAmongOthers()) {
                property.types = types.filterTo(LinkedHashSet()) { it != NULL_TYPE }
            }
        }
    }

    private fun Set<String>?.admitsNullAmongOthers(): Boolean =
        this != null && NULL_TYPE in this && size > 1

    private fun problem(description: String): ApiResponse =
        ApiResponse().description(description).content(problemContent())

    private fun problemContent(): Content =
        Content().addMediaType(
            PROBLEM_JSON,
            MediaType().schema(Schema<Any>().`$ref`(PROBLEM_SCHEMA_REF)),
        )

    private fun ApiResponse.isProblem(): Boolean {
        val media = content?.takeIf { it.size == 1 }?.get(PROBLEM_JSON) ?: return false
        return media.schema?.`$ref` == PROBLEM_SCHEMA_REF
    }

    /** A `4xx` or `5xx` key; `default` and the `2xx` and `3xx` of a route are not errors. */
    private fun isError(status: String): Boolean = status.firstOrNull() in ERROR_CLASSES

    private fun ApiResponse.addHeader(
        name: String,
        reference: String,
    ) {
        if (headers?.containsKey(name) != true) addHeaderObject(name, Header().`$ref`(reference))
    }

    private fun sharedHeaders(): Map<String, Header> =
        mapOf(
            "RequestId" to
                header(
                    "Identifier of this request: the client's `X-Request-Id` when it is " +
                        "acceptable, otherwise a generated one. Also the `request_id` of an " +
                        "error body.",
                    StringSchema(),
                ),
            "IdempotencyKeyEcho" to
                header(
                    "The idempotency key the request ran under: the client's, or the one the " +
                        "server generated.",
                    StringSchema().format("uuid"),
                ),
            "IdempotencyReplayed" to
                header(
                    "`true` when the response was replayed from a completed mutation.",
                    Schema<Boolean>().type("boolean"),
                ),
            "RateLimitLimit" to header("Request limit for the current window.", IntegerSchema()),
            "RateLimitRemaining" to
                header("Requests remaining in the current window.", IntegerSchema()),
            "RateLimitReset" to
                header(
                    "Unix time, in seconds, at which the current window resets.",
                    IntegerSchema().format("int64"),
                ),
            "RetryAfter" to header("Seconds to wait before retrying.", IntegerSchema()),
        )

    private fun header(
        description: String,
        schema: Schema<*>,
    ): Header = Header().description(description).schema(schema)

    private companion object {
        const val REQUEST_SUFFIX = "Request"
        const val BODY_CARRIED_READ = "x-body-carried-read"
        const val NULL_TYPE = "null"
        const val UNAUTHENTICATED = "401"
        const val FORBIDDEN = "403"
        const val BAD_REQUEST = "400"
        const val NOT_FOUND = "404"
        const val CONFLICT = "409"
        const val UNPROCESSABLE = "422"
        const val UNSUPPORTED_MEDIA_TYPE = "415"
        const val CONTENT_TOO_LARGE = "413"
        const val INTERNAL_SERVER_ERROR = "500"
        const val SERVICE_UNAVAILABLE = "503"
        val ERROR_CLASSES = setOf('4', '5')
        const val TOO_MANY_REQUESTS = "429"
        const val APPLICATION_JSON = "application/json"
        const val PROBLEM_JSON = "application/problem+json"
        const val PROBLEM_SCHEMA_REF = "#/components/schemas/ApiProblem"
        const val IDEMPOTENCY_KEY_REF = "#/components/parameters/IdempotencyKey"
        const val REQUEST_ID_HEADER_REF = "#/components/headers/RequestId"
        const val KEY_ECHO_REF = "#/components/headers/IdempotencyKeyEcho"
        const val REPLAYED_REF = "#/components/headers/IdempotencyReplayed"
        const val RETRY_AFTER_REF = "#/components/headers/RetryAfter"
        val SHARED_REQUEST_PARAMETERS =
            listOf("#/components/parameters/RequestId", "#/components/parameters/CorrelationId")
        val RATE_LIMIT_HEADERS =
            listOf(
                "RateLimit-Limit" to "#/components/headers/RateLimitLimit",
                "RateLimit-Remaining" to "#/components/headers/RateLimitRemaining",
                "RateLimit-Reset" to "#/components/headers/RateLimitReset",
            )
    }
}

/**
 * The description the shared customizer gives each error it adds. One list, read by the customizer
 * and by the rule that keeps a controller from restating them (`ControllerErrorResponseRuleTests`):
 * a route that repeats one of these says nothing the document does not already say.
 */
internal object SharedErrorDescriptions {
    const val UNAUTHENTICATED = "Unauthenticated"
    const val FORBIDDEN = "Forbidden"
    const val INVALID_REQUEST = "Invalid request"
    const val NOT_FOUND = "Not found"
    const val CONFLICT = "Conflicts with the current state"
    const val UNPROCESSABLE = "A business rule refused the request"
    const val UNSUPPORTED_MEDIA_TYPE = "The request body is not `application/json`"
    const val CONTENT_TOO_LARGE = "The request body exceeds the allowed size"
    const val TOO_MANY_REQUESTS =
        "Rate limit exceeded (`Retry-After` says when to retry), or the limiter is unavailable."
    const val INTERNAL_SERVER_ERROR = "An unexpected error; the body carries only a request id"
    const val SERVICE_UNAVAILABLE =
        "Keycloak, the session store or the document store, whichever the request needs, is " +
            "unavailable; `Retry-After` says when to retry"
}
