package com.finaxis.platform.common.web.api

import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.SpecVersion
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.BinarySchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import io.swagger.v3.oas.models.security.SecurityScheme
import org.springdoc.core.customizers.GlobalOperationCustomizer
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springdoc.core.utils.SpringDocAnnotationsUtils
import org.springdoc.core.utils.SpringDocUtils
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

/** Configures the shared public OpenAPI contract for every versioned REST endpoint. */
@Configuration(proxyBeanMethods = false)
class FoundationOpenApiConfiguration {
    init {
        // The CSV export returns a `StreamingResponseBody`. Without this, springdoc registers an
        // empty component for it (no property exists for it) whenever an error response names no
        // body of its own, and nothing references that component. A stream is a binary string.
        SpringDocUtils
            .getConfig()
            .replaceWithSchema(StreamingResponseBody::class.java, BinarySchema())
    }

    /** Provides API metadata, bearer authentication, and reusable public API components. */
    @Bean
    fun openApi(): OpenAPI =
        OpenAPI()
            .info(apiInfo())
            .components(components())

    /**
     * Documents the active organisation transport on every operation except the two that
     * establish it: organisation discovery and organisation selection. Every other operation,
     * including platform-administration routes and branch selection, resolves its caller from
     * the active organisation context and therefore needs it documented.
     */
    @Bean
    fun activeOrganisationContextOperationCustomizer(): GlobalOperationCustomizer =
        GlobalOperationCustomizer { operation, handlerMethod ->
            if (handlerMethod.requiresActiveOrganisationContext()) {
                val parameters = operation.parameters ?: mutableListOf()
                if (parameters.none { it.`$ref` == ACTIVE_ORGANISATION_CONTEXT_PARAMETER_REF }) {
                    parameters.add(
                        Parameter().`$ref`(ACTIVE_ORGANISATION_CONTEXT_PARAMETER_REF),
                    )
                    operation.parameters = parameters
                }
            }
            operation
        }

    /**
     * Renames every published schema property to the wire name [ApiJsonCodec] really reads and
     * writes. Springdoc resolves schemas with its own camelCase Jackson 2 mapper, so without this
     * a client generated from the document sends camelCase and is rejected with `invalid_json`.
     * The naming strategy is taken from the codec's mapper, so the two cannot drift apart.
     */
    @Bean
    fun wireNamingOpenApiCustomizer(apiJsonCodec: ApiJsonCodec): OpenApiCustomizer =
        OpenApiCustomizer { openApi ->
            publishSharedSchemas(openApi)
            val naming = apiJsonCodec.mapper.serializationConfig().propertyNamingStrategy
            publishedSchemas(openApi).forEach {
                it.renameProperties { name ->
                    naming.nameForField(null, null, name)
                }
                it.useWireDateFormat()
            }
        }

    /**
     * Documents the `sort_dir` values every list endpoint accepts. The service layer upper-cases
     * the value, so the lower-case spelling is accepted too, but the canonical form is published.
     * A description the operation already declares (the audit searches say what they sort by) is
     * kept; the generic one fills only a missing description.
     */
    @Bean
    fun sortDirectionOperationCustomizer(): GlobalOperationCustomizer =
        GlobalOperationCustomizer { operation, _ ->
            operation.parameters
                ?.filter { it.name == SORT_DIR_PARAMETER && it.`$ref` == null }
                ?.forEach { parameter ->
                    parameter.description =
                        parameter.description ?: "Sort direction. Case-insensitive."
                    parameter.schema = StringSchema().apply { enum = SORT_DIRECTIONS }
                }
            operation
        }

    /**
     * Publishes the shared error and page schemas, resolved by springdoc itself when the document
     * is built so they match what a controller reference produces (a `type`, a `required` list).
     * Called first by [wireNamingOpenApiCustomizer], so the wire naming covers them too.
     */
    private fun publishSharedSchemas(openApi: OpenAPI) {
        val components = openApi.components ?: Components().also { openApi.components = it }
        listOf(ApiProblem::class.java, ApiViolation::class.java)
            .forEach {
                SpringDocAnnotationsUtils.extractSchema(
                    components,
                    it,
                    null,
                    emptyArray(),
                    SpecVersion.V31,
                )
            }
    }

    private fun apiInfo(): Info =
        Info()
            .title("Finaxis Platform API")
            .version("v1")
            .description("Business dates use the `dd-MM-yyyy` format, for example `25-07-2026`.")

    private fun components(): Components =
        Components()
            .addSecuritySchemes(
                "bearer-key",
                SecurityScheme()
                    .type(SecurityScheme.Type.HTTP)
                    .scheme("bearer")
                    .bearerFormat("JWT"),
            ).addSchemas(
                "BusinessDate",
                StringSchema()
                    .description("Business date formatted as dd-MM-yyyy.")
                    .example("25-07-2026"),
            ).addHeaderParameters()

    private fun Components.addHeaderParameters(): Components =
        addParameters(
            "RequestId",
            headerParameter(
                ApiProblemFactory.REQUEST_ID_HEADER,
                "Optional request correlation identifier: 8 to 64 characters of " +
                    "[A-Za-z0-9._-]. Any other value is ignored and the server generates one.",
            ),
        ).addParameters(
            "CorrelationId",
            headerParameter(
                ApiProblemFactory.CORRELATION_ID_HEADER,
                "Optional cross-request correlation identifier recorded on audit events and " +
                    "posting requests: 8 to 64 characters of [A-Za-z0-9._-]. When it is " +
                    "absent or any other value, the request id is used instead.",
            ),
        ).addParameters(
            "IdempotencyKey",
            headerParameter(
                IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER,
                "Optional UUID; the server generates one when omitted.",
                format = "uuid",
            ),
        ).addParameters(
            "ActiveOrganisationContext",
            headerParameter(
                name = ActiveOrganisationContextService.HEADER,
                description =
                    "Signed active organisation context token. Required unless the caller " +
                        "already has an established active-organisation session, for " +
                        "example a browser client that completed selection earlier in the " +
                        "same session.",
            ),
        )

    private fun publishedSchemas(openApi: OpenAPI): List<Schema<*>> =
        openApi.components
            ?.schemas
            ?.values
            .orEmpty() +
            openApi.paths
                ?.values
                .orEmpty()
                .flatMap { it.readOperations() }
                .flatMap { operation ->
                    (
                        operation.requestBody
                            ?.content
                            ?.values
                            .orEmpty()
                    ) +
                        operation.responses
                            ?.values
                            .orEmpty()
                            .flatMap { it.content?.values.orEmpty() }
                }.mapNotNull { it.schema }

    private fun headerParameter(
        name: String,
        description: String,
        type: String = "string",
        format: String? = null,
    ): Parameter =
        Parameter()
            .name(name)
            .description(description)
            .`in`("header")
            .schema(Schema<Any>().type(type).format(format))

    private fun HandlerMethod.requiresActiveOrganisationContext(): Boolean =
        !(beanType.simpleName == "AuthController" && method.name in CONTEXT_FREE_AUTH_OPERATIONS)

    private companion object {
        const val ACTIVE_ORGANISATION_CONTEXT_PARAMETER_REF =
            "#/components/parameters/ActiveOrganisationContext"

        // AuthController.availableOrganisations() and .selectOrganisation() are the only
        // operations that run before an active organisation context exists. Every other
        // operation, including AuthController.selectBranch()/.availableBranches() and every
        // platform-administration controller, resolves its caller from that context.
        const val SORT_DIR_PARAMETER = "sort_dir"
        val SORT_DIRECTIONS = listOf("ASC", "DESC")
        val CONTEXT_FREE_AUTH_OPERATIONS = setOf("availableOrganisations", "selectOrganisation")
    }
}

/**
 * A `LocalDate` is published by springdoc as `format: date` (RFC 3339 `yyyy-MM-dd`), but the wire
 * format is `dd-MM-yyyy`: a client generated from the document would send a value the API refuses,
 * and every `example` would fail its own schema. The format is replaced by the pattern.
 */
private fun Schema<*>.useWireDateFormat() {
    if (format == "date") {
        format = null
        pattern = WIRE_DATE_PATTERN
    }
    properties?.values?.forEach { it.useWireDateFormat() }
    listOfNotNull(items, additionalProperties as? Schema<*>)
        .plus(allOf.orEmpty())
        .plus(anyOf.orEmpty())
        .plus(oneOf.orEmpty())
        .forEach { it.useWireDateFormat() }
}

private const val WIRE_DATE_PATTERN = "^\\d{2}-\\d{2}-\\d{4}$"

private fun Schema<*>.renameProperties(rename: (String) -> String) {
    val renamed = properties?.entries?.associate { (name, schema) -> rename(name) to schema }
    if (renamed != null) {
        properties = LinkedHashMap(renamed)
        required = required?.map(rename)
    }
    properties?.values?.forEach { it.renameProperties(rename) }
    listOfNotNull(items, additionalProperties as? Schema<*>)
        .plus(allOf.orEmpty())
        .plus(anyOf.orEmpty())
        .plus(oneOf.orEmpty())
        .forEach { it.renameProperties(rename) }
}
