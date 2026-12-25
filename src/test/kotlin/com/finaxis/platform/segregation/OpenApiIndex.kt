package com.finaxis.platform.segregation

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.publishedPath
import org.springframework.http.HttpStatus
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode

/**
 * A query parameter as the OpenAPI document publishes it. A list of uuids is [uuid]: a probe
 * sends it one identifier, which is a list of one. [structured] is true when the schema is any
 * other array or an object: such a parameter cannot be probed by a single identifier.
 */
data class QueryParameter(
    val name: String,
    val required: Boolean,
    val uuid: Boolean,
    val structured: Boolean,
)

/** What the document says about one operation. */
data class OperationInfo(
    val queryParameters: List<QueryParameter>,
    /** Component name of the JSON request body, if the body is a named schema. */
    val bodySchema: String?,
    val bodyRequired: Boolean,
    /** Wire paths of every `format: uuid` property of the body, e.g. `lines[].gl_account_id`. */
    val bodyUuidPaths: List<String>,
)

/**
 * The published OpenAPI document (`/v3/api-docs`), indexed by operation, so the probes learn the
 * wire names of parameters and body fields from what the application publishes (decision J).
 *
 * It fails loudly rather than answering nothing: a `$ref` that names no component, or a body
 * schema that uses `oneOf`, `anyOf` or `additionalProperties`, which the uuid walk cannot read,
 * throws, so a shape it does not understand cannot hide an identifier from the probes.
 */
class OpenApiIndex(
    private val document: JsonNode,
) {
    private val schemas: JsonNode = document.path("components").path("schemas")

    /** The operation of [route] (`{version}` replaced by `v1`), or fails naming the route. */
    fun operation(route: RouteInfo): OperationInfo =
        checkNotNull(operationOrNull(route)) {
            "${route.key} has no OpenAPI operation at ${publishedPath(route.pattern)}"
        }

    /** The operation of [route], or null when the document does not publish one. */
    fun operationOrNull(route: RouteInfo): OperationInfo? {
        val node =
            document
                .path("paths")
                .path(publishedPath(route.pattern))
                .path(route.method.name().lowercase())
        if (node.isMissingNode) return null
        val body = resolve(node.path("requestBody"), REQUEST_BODIES)
        val bodySchema = body.path("content").path(JSON).path("schema")
        val bodySchemaName =
            bodySchema
                .path(REF)
                .takeUnless { it.isMissingNode }
                ?.asString()
                ?.let(::nameOf)
        val uuidPaths =
            if (bodySchema.isMissingNode) emptyList() else uuidPaths(bodySchema, "", 0)
        return OperationInfo(
            queryParameters = queryParameters(node.path("parameters")),
            bodySchema = bodySchemaName,
            bodyRequired = body.path("required").asBoolean(),
            bodyUuidPaths = uuidPaths,
        )
    }

    private fun queryParameters(parameters: JsonNode): List<QueryParameter> =
        parameters
            .map { raw -> resolve(raw, PARAMETERS) }
            .filter { it.path("in").asString() == "query" }
            .map { parameter ->
                val schema = resolve(parameter.path("schema"), SCHEMAS)
                val uuidList =
                    hasType(schema, "array") &&
                        resolve(schema.path("items"), SCHEMAS).path("format").asString() == UUID
                QueryParameter(
                    name = parameter.path("name").asString(),
                    required = parameter.path("required").asBoolean(),
                    uuid = uuidList || schema.path("format").asString() == UUID,
                    structured =
                        !uuidList && (hasType(schema, "array") || hasType(schema, "object")),
                )
            }

    /**
     * The uuid paths under [node], following `$ref`s, arrays as `[]` and nested objects. A schema
     * built from `oneOf`, `anyOf` or `additionalProperties` throws: its uuids cannot be listed.
     */
    private fun uuidPaths(
        node: JsonNode,
        prefix: String,
        depth: Int,
    ): List<String> {
        val resolved = resolve(node, SCHEMAS)
        if (resolved.isMissingNode) return emptyList()
        val location = prefix.ifEmpty { "the body root" }
        check(depth <= MAX_DEPTH) {
            "The body schema at $location nests deeper than $MAX_DEPTH levels, which the uuid " +
                "walk cannot read; teach OpenApiIndex the shape before the probes rely on it"
        }
        val schema = unwrapNullable(resolved, prefix)
        refuseUnsupportedComposition(schema, prefix)
        return when {
            schema.path("format").asString() == UUID -> {
                if (prefix.isEmpty()) emptyList() else listOf(prefix)
            }

            hasType(schema, "array") -> {
                uuidPaths(schema.path("items"), "$prefix[]", depth + 1)
            }

            schema.has("properties") -> {
                schema.path("properties").properties().flatMap { (name, child) ->
                    val childPrefix = if (prefix.isEmpty()) name else "$prefix.$name"
                    uuidPaths(child, childPrefix, depth + 1)
                }
            }

            schema.has("allOf") -> {
                schema.path("allOf").flatMap { uuidPaths(it, prefix, depth + 1) }
            }

            else -> {
                check(!isBareObject(schema)) {
                    "The body schema at $location is an object with no properties and no " +
                        "additionalProperties, which the uuid walk cannot read; teach " +
                        "OpenApiIndex the shape before the probes rely on it"
                }
                emptyList()
            }
        }
    }

    /**
     * Whether [schema] is an object that names neither its properties nor its extra properties: a
     * shape that could hold an identifier the walk cannot see. `additionalProperties: false` says
     * there are none, so it is not bare.
     */
    private fun isBareObject(schema: JsonNode): Boolean =
        hasType(schema, "object") && !schema.has("properties") && !schema.has(ADDITIONAL)

    /**
     * The schema a nullable wrapper stands for: springdoc publishes a nullable `$ref` as `oneOf`
     * (or `anyOf`) of the schema and `{type: null}`. Exactly one non-null branch is that schema and
     * is returned; a union of several non-null branches is not, and fails naming the keyword.
     */
    private fun unwrapNullable(
        schema: JsonNode,
        prefix: String,
    ): JsonNode {
        val keyword = listOf("oneOf", "anyOf").firstOrNull { schema.has(it) } ?: return schema
        val branches = schema.path(keyword).filterNot { hasType(resolve(it, SCHEMAS), "null") }
        val location = prefix.ifEmpty { "the body root" }
        check(branches.size == 1) {
            "The body schema at $location uses $keyword with ${branches.size} non-null branches, " +
                "which the uuid walk cannot read; teach OpenApiIndex the shape before the probes " +
                "rely on it"
        }
        return resolve(branches.single(), SCHEMAS)
    }

    /**
     * Refuses a schema the walk cannot read. A map (`additionalProperties`) is accepted only when
     * its values are a plain scalar that is not a uuid, or it forbids extra properties: a
     * `Map<String, String>` such as a branch's address has no uuid field a probe could target, so
     * it is not a hiding place; any other map could hold one.
     */
    private fun refuseUnsupportedComposition(
        schema: JsonNode,
        prefix: String,
    ) {
        val found =
            UNSUPPORTED_COMPOSITIONS.filter { keyword ->
                schema.has(keyword) && !(keyword == ADDITIONAL && isScalarMap(schema))
            }
        val location = prefix.ifEmpty { "the body root" }
        check(found.isEmpty()) {
            "The body schema at $location uses ${found.joinToString()}, which the uuid walk " +
                "cannot read; teach OpenApiIndex the shape before the probes rely on it"
        }
    }

    /** Whether [schema] is a map of plain non-uuid scalars, or one that forbids extra fields. */
    private fun isScalarMap(schema: JsonNode): Boolean {
        val additional = schema.path(ADDITIONAL)
        if (additional.isBoolean) return !additional.asBoolean()
        return additional.isObject &&
            !additional.has(REF) &&
            additional.path("format").asString() != UUID &&
            SCALAR_TYPES.any { hasType(additional, it) }
    }

    /** Whether [schema]'s `type` is [type], or a list naming it (OpenAPI 3.1). */
    private fun hasType(
        schema: JsonNode,
        type: String,
    ): Boolean {
        val declared = schema.path("type")
        return if (declared.isArray) {
            declared.any { it.asString() == type }
        } else {
            declared.asString() == type
        }
    }

    /** Follows a `$ref` into [section] (`schemas` for the schema component map), else [node]. */
    private fun resolve(
        node: JsonNode,
        section: String,
    ): JsonNode {
        val reference = node.path(REF)
        if (reference.isMissingNode) return node
        val target = if (section == SCHEMAS) schemas else document.path("components").path(section)
        val resolved = target.path(nameOf(reference.asString()))
        check(!resolved.isMissingNode) {
            "The document's \$ref ${reference.asString()} names no $section component"
        }
        return resolved
    }

    private fun nameOf(reference: String): String = reference.substringAfterLast('/')

    companion object {
        private const val JSON = "application/json"
        private const val REF = "\$ref"
        private const val UUID = "uuid"
        private const val SCHEMAS = "schemas"
        private const val PARAMETERS = "parameters"
        private const val REQUEST_BODIES = "requestBodies"
        private const val MAX_DEPTH = 16
        private const val ADDITIONAL = "additionalProperties"
        private val UNSUPPORTED_COMPOSITIONS = listOf("oneOf", "anyOf", ADDITIONAL)
        private val SCALAR_TYPES = listOf("string", "number", "integer", "boolean")

        /** Reads the published document of [mockMvc] (`GET /v3/api-docs`). */
        fun load(
            mockMvc: MockMvc,
            codec: ApiJsonCodec,
        ): OpenApiIndex {
            val result = mockMvc.get("/v3/api-docs").andReturn()
            check(result.response.status == HttpStatus.OK.value()) {
                "GET /v3/api-docs answered ${result.response.status}"
            }
            return OpenApiIndex(codec.mapper.readTree(result.response.contentAsString))
        }
    }
}
