package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.request
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals

/** Calls the payments routes as one person of one tenant (#568). */
internal class PaymentRequests(
    private val mockMvc: MockMvc,
    private val codec: ApiJsonCodec,
) {
    /** The person who calls: [user] with [organisation], and [branch] if any, selected. */
    data class Caller(
        val organisation: UUID,
        val user: UUID,
        val branch: UUID? = null,
    )

    /** Reads [path]. */
    fun get(
        caller: Caller,
        path: String,
    ): ResultActionsDsl = mockMvc.get(path) { with(authentication(token(caller))) }

    /** Sends [body] to [path] under the idempotency key [key]. */
    fun send(
        caller: Caller,
        path: String,
        body: Map<String, Any?>? = null,
        method: HttpMethod = HttpMethod.POST,
        key: UUID = uuidV7(),
    ): ResultActionsDsl =
        mockMvc.request(method, path) {
            with(authentication(token(caller)))
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
            contentType = MediaType.APPLICATION_JSON
            content = body?.let(codec.mapper::writeValueAsString).orEmpty()
        }

    /** The body of an answer that must have the status [expected]. */
    fun ResultActionsDsl.expect(expected: Int): JsonNode {
        val response = andReturn().response
        assertEquals(expected, response.status, response.contentAsString)
        return codec.mapper.readTree(response.contentAsString)
    }

    /** Requires the refusal [code] with the status [status]. */
    fun ResultActionsDsl.refused(
        status: Int,
        code: String,
    ) = assertEquals(code, expect(status).text("code"))

    private fun token(caller: Caller) =
        AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = caller.user,
                keycloakSubject = "subject-${caller.user}",
                organisationId = caller.organisation,
                membershipId = uuidV7(),
                branchId = caller.branch,
                email = "${caller.user}@payments.test",
                fullName = "Payments test",
                permissions =
                    setOf(
                        PaymentPermissions.SETTLEMENT_VIEW,
                        PaymentPermissions.SETTLEMENT_PROPOSE,
                        PaymentPermissions.SETTLEMENT_APPROVE,
                        PaymentPermissions.PROFILE_MANAGE,
                        PaymentPermissions.TILL_VIEW,
                        PaymentPermissions.TILL_MANAGE,
                        PaymentPermissions.SESSION_OPERATE,
                        PaymentPermissions.SESSION_SUPERVISE,
                        PaymentPermissions.TRANSFER_REQUEST,
                        PaymentPermissions.TRANSFER_APPROVE,
                    ),
            ),
        )
}

/** The text of [field]. */
internal fun JsonNode.text(field: String): String = required(field).asString()

/** The id of a record. */
internal fun JsonNode.id(): UUID = UUID.fromString(text("id"))
