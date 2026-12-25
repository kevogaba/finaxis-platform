package com.finaxis.platform.segregation

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import tools.jackson.databind.json.JsonMapper

/**
 * The OpenAPI index reads a published document strictly (decision J; Adjustments item 4): a
 * `$ref` body is followed, a map of plain scalars is no hiding place, and a shape the uuid walk
 * cannot read, or a `$ref` that names nothing, fails instead of answering nothing.
 */
class OpenApiIndexTests {
    private val mapper = JsonMapper.builder().build()

    private val post =
        RouteInfo(
            method = HttpMethod.POST,
            pattern = "/api/{version}/tenant/things",
            controller = "x.Controller",
            handler = "Controller#create",
            scope = RouteScope.TENANT,
            pathVariables = emptyList(),
        )

    /** Builds an index whose one POST operation carries [requestBody] and [schemas]. */
    private fun index(
        requestBody: String,
        schemas: String = "{}",
        requestBodies: String = "{}",
    ): OpenApiIndex {
        val json =
            """
            {
              "paths": { "/api/v1/tenant/things": { "post": { "requestBody": $requestBody } } },
              "components": { "schemas": $schemas, "requestBodies": $requestBodies }
            }
            """.trimIndent()
        return OpenApiIndex(mapper.readTree(json))
    }

    /** A JSON body whose schema is [schema], as `application/json`. */
    private fun inlineBody(schema: String): String =
        """{ "required": true, "content": { "application/json": { "schema": $schema } } }"""

    @Test
    fun `a request body given as a reference is followed`() {
        val body = """{ "${'$'}ref": "#/components/requestBodies/Thing" }"""
        val requestBodies =
            """
            { "Thing": { "required": true, "content": { "application/json":
                { "schema": { "${'$'}ref": "#/components/schemas/Body" } } } } }
            """.trimIndent()
        val schemas =
            """
            { "Body": { "type": "object", "properties": {
                "gl_account_id": { "type": "string", "format": "uuid" } } } }
            """.trimIndent()

        val operation = index(body, schemas, requestBodies).operation(post)

        assertThat(operation.bodySchema).isEqualTo("Body")
        assertThat(operation.bodyRequired).isTrue()
        assertThat(operation.bodyUuidPaths).containsExactly("gl_account_id")
    }

    @Test
    fun `a list of uuids in the query is probed as a uuid, any other list is structured`() {
        val json =
            """
            { "paths": { "/api/v1/tenant/things": { "post": { "parameters": [
              { "name": "ids", "in": "query", "schema":
                  { "type": "array", "items": { "type": "string", "format": "uuid" } } },
              { "name": "names", "in": "query", "schema":
                  { "type": "array", "items": { "type": "string" } } } ] } } } }
            """.trimIndent()

        val (ids, names) = OpenApiIndex(mapper.readTree(json)).operation(post).queryParameters

        assertThat(ids.uuid to ids.structured).isEqualTo(true to false)
        assertThat(names.uuid to names.structured).isEqualTo(false to true)
    }

    @Test
    fun `a map of plain scalars is read as holding no identifier`() {
        val schema =
            """{ "type": "object", "properties": { "address": { "type": "object",
                "additionalProperties": { "type": "string" } } } }"""

        val operation = index(inlineBody(schema)).operation(post)

        assertThat(operation.bodyUuidPaths).isEmpty()
    }

    @Test
    fun `a map of uuids is refused rather than read as empty`() {
        val schema =
            """
            { "type": "object",
              "additionalProperties": { "type": "string", "format": "uuid" } }
            """.trimIndent()

        assertThatThrownBy { index(inlineBody(schema)).operation(post) }
            .hasMessageContaining("additionalProperties")
    }

    @Test
    fun `a bare object with no properties is refused rather than read as empty`() {
        val schema = """{ "type": "object" }"""

        assertThatThrownBy { index(inlineBody(schema)).operation(post) }
            .hasMessageContaining("the body root")
    }

    @Test
    fun `an object that forbids extra properties is read as holding no identifier`() {
        val schema = """{ "type": "object", "additionalProperties": false }"""

        val operation = index(inlineBody(schema)).operation(post)

        assertThat(operation.bodyUuidPaths).isEmpty()
    }

    @Test
    fun `a body nested deeper than the walk reads is refused naming where`() {
        val depth = 20
        val schema =
            "{ \"type\": \"array\", \"items\": ".repeat(depth) +
                "{ \"type\": \"string\", \"format\": \"uuid\" }" +
                " }".repeat(depth)
        val body = inlineBody(""" { "type": "object", "properties": { "deep": $schema } } """)

        assertThatThrownBy { index(body).operation(post) }
            .hasMessageContaining("deep")
            .hasMessageContaining("nests deeper")
    }

    @Test
    fun `a nullable reference is read through its one non-null branch`() {
        val schema =
            """{ "type": "object", "properties": { "layout": { "oneOf": [
                { "${'$'}ref": "#/components/schemas/Layout" }, { "type": "null" } ] } } }"""
        val schemas =
            """{ "Layout": { "type": "object", "properties": {
                "root_account_id": { "type": "string", "format": "uuid" } } } }"""

        val operation = index(inlineBody(schema), schemas).operation(post)

        assertThat(operation.bodyUuidPaths).containsExactly("layout.root_account_id")
    }

    @Test
    fun `a oneOf body is refused rather than read as empty`() {
        val schema = """{ "oneOf": [ { "type": "object" }, { "type": "string" } ] }"""

        assertThatThrownBy { index(inlineBody(schema)).operation(post) }
            .hasMessageContaining("oneOf")
    }

    @Test
    fun `a reference that names no component fails`() {
        val body = inlineBody("""{ "${'$'}ref": "#/components/schemas/Missing" }""")

        assertThatThrownBy { index(body).operation(post) }
            .hasMessageContaining("Missing")
    }
}
