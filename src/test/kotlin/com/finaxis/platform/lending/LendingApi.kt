package com.finaxis.platform.lending

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Calls the lending routes as a person of a tenant. The token carries every authority the routes
 * gate on, so what refuses a person is the service's own check.
 */
internal class LendingApi(
    private val mockMvc: MockMvc,
    private val codec: ApiJsonCodec,
    private val authorities: Set<String>,
    /** The branch a person of a tenant has selected; none unless a test posts to the ledger. */
    private val branchOf: (UUID) -> UUID? = { null },
) {
    /** `POST` [path] as [person] of [organisation], under the idempotency key [key]. */
    fun post(
        organisation: UUID,
        person: UUID,
        path: String,
        body: Map<String, Any?>? = null,
        key: UUID = uuidV7(),
    ): Answer =
        Answer(
            mockMvc.post(path) {
                with(authentication(token(organisation, person)))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                content = body?.let(codec.mapper::writeValueAsString).orEmpty()
            },
        )

    /** `PUT` [path] as [person] of [organisation]. */
    fun put(
        organisation: UUID,
        person: UUID,
        path: String,
        body: Map<String, Any?>,
    ): Answer =
        Answer(
            mockMvc.put(path) {
                with(authentication(token(organisation, person)))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = codec.mapper.writeValueAsString(body)
            },
        )

    /** `POST` the file [content] itself to [path] as [person] of [organisation]. */
    fun upload(
        organisation: UUID,
        person: UUID,
        path: String,
        content: ByteArray,
    ): Answer =
        Answer(
            mockMvc.post(path) {
                with(authentication(token(organisation, person)))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_PDF
                this.content = content
            },
        )

    /** `GET` [path] as [person] of [organisation]. */
    fun get(
        organisation: UUID,
        person: UUID,
        path: String,
    ): Answer = Answer(mockMvc.get(path) { with(authentication(token(organisation, person))) })

    /** What a route answered. */
    inner class Answer(
        result: ResultActionsDsl,
    ) {
        private val response = result.andReturn().response

        /** The status alone, for a race. */
        val status: Int = response.status

        /** The body as it is, for a file. */
        val bytes: ByteArray get() = response.contentAsByteArray

        /** The header [name], or null. */
        fun header(name: String): String? = response.getHeader(name)

        /** The body, once the status is [status]. */
        fun expect(status: Int): JsonNode {
            assertEquals(status, response.status, response.contentAsString)
            return codec.mapper.readTree(response.contentAsString)
        }

        /** Requires a refusal with [status] and [code]. */
        fun refused(
            status: Int,
            code: String,
        ) = assertEquals(code, expect(status).text("code"))
    }

    private fun token(
        organisation: UUID,
        person: UUID,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = person,
            keycloakSubject = "subject-$person",
            organisationId = organisation,
            membershipId = uuidV7(),
            branchId = branchOf(organisation),
            email = "$person@lending.test",
            fullName = "Lending test",
            permissions = authorities,
        ),
    )
}

/** The text of [field], which has to be there. */
internal fun JsonNode.text(field: String): String = required(field).asString()

/** The `id` of an answer. */
internal fun JsonNode.id(): UUID = UUID.fromString(text("id"))

/** The entries of a page. */
internal fun JsonNode.items(): List<JsonNode> = required("items").values().toList()

/** The date as the API writes it. */
internal fun LocalDate.asApiDate(): String = format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))
