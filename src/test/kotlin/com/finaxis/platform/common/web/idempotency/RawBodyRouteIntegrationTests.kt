package com.finaxis.platform.common.web.idempotency

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest
import java.util.UUID

private const val MAX_BYTES = 5 * 1024 * 1024
private const val RAW_PATTERN = "/api/{version}/test-raw/{id}"
private const val RAW_PATH = "/api/v1/test-raw/1"

@Import(PostgresTestConfiguration::class, RawBodyRouteIntegrationTests.RawRoute::class)
@SpringBootTest(
    properties = [
        "finaxis.rate-limit.policies.auth-selection.capacity=100",
        "finaxis.rate-limit.policies.auth-selection.refill-tokens=100",
    ],
)
@AutoConfigureMockMvc
class RawBodyRouteIntegrationTests(
    @Autowired private val mockMvc: MockMvc,
) {
    private lateinit var contextToken: String

    @BeforeEach
    fun selectOrganisation() {
        val response =
            mockMvc
                .post("/api/v1/auth/select-organisation") {
                    with(localJwt())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"organisation_id":"$ORGANISATION_ID"}"""
                }.andExpect { status { isOk() } }
                .andReturn()
                .response
        contextToken = JsonPath.read(response.contentAsString, "$.context_token")
    }

    @Test
    fun `a body of exactly the route limit reaches the controller byte for byte`() {
        // Every byte value, NUL included: no filter on the path may treat the body as text.
        val bytes = ByteArray(MAX_BYTES) { it.toByte() }

        upload(UUID.randomUUID(), bytes).andExpect {
            status { isOk() }
            jsonPath("$.size") { value(MAX_BYTES) }
            jsonPath("$.sha256") { value(sha256(bytes)) }
        }
    }

    @Test
    fun `one byte over the route limit is refused from its declared length`() {
        upload(UUID.randomUUID(), ByteArray(MAX_BYTES + 1)).andExpect {
            status { isContentTooLarge() }
            jsonPath("$.code") { value("request_body_too_large") }
        }
    }

    @Test
    fun `one byte over the route limit is refused without a declared length`() {
        val request = CountingUnknownLengthRequestBuilder()

        mockMvc
            .perform(
                request
                    .uri(RAW_PATH)
                    .with(localJwt())
                    .header(ActiveOrganisationContextService.HEADER, contextToken)
                    .header("Transfer-Encoding", "chunked")
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .content(ByteArray(MAX_BYTES + 100)),
            ).andExpect(status().isContentTooLarge)
            .andExpect(jsonPath("$.code").value("request_body_too_large"))

        assertThat(request.bytesRead).isEqualTo(MAX_BYTES + 1)
    }

    @Test
    fun `the same key replays the same bytes and conflicts with other bytes or type`() {
        val key = UUID.randomUUID()
        val bytes = byteArrayOf(0, -1, 0, 1)

        upload(key, bytes).andExpect { status { isOk() } }
        upload(key, bytes).andExpect {
            status { isOk() }
            header { string("Idempotency-Replayed", "true") }
            jsonPath("$.sha256") { value(sha256(bytes)) }
        }
        listOf(
            upload(key, byteArrayOf(0, -1, 0, 2)),
            upload(key, bytes, MediaType.IMAGE_PNG),
        ).forEach { refused ->
            refused.andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("idempotency_key_reused") }
            }
        }
    }

    @Test
    fun `a raw PUT sent as a form keeps its bytes`() {
        val bytes = "a=1&b=%00+2".toByteArray()

        mockMvc
            .put(RAW_PATH) {
                with(localJwt())
                header(ActiveOrganisationContextService.HEADER, contextToken)
                contentType = MediaType.APPLICATION_FORM_URLENCODED
                content = bytes
            }.andExpect {
                status { isOk() }
                jsonPath("$.size") { value(bytes.size) }
                jsonPath("$.sha256") { value(sha256(bytes)) }
            }
    }

    @Test
    fun `a json route still refuses a body over one mebibyte`() {
        mockMvc
            .post("/api/v1/auth/select-organisation") {
                with(localJwt())
                contentType = MediaType.APPLICATION_JSON
                content = """{"padding":"${"x".repeat(1_048_576)}"}"""
            }.andExpect {
                status { isContentTooLarge() }
                jsonPath("$.code") { value("request_body_too_large") }
            }
    }

    private fun upload(
        key: UUID,
        bytes: ByteArray,
        type: MediaType = MediaType.APPLICATION_OCTET_STREAM,
    ): ResultActionsDsl =
        mockMvc.post(RAW_PATH) {
            with(localJwt())
            header(ActiveOrganisationContextService.HEADER, contextToken)
            header("Idempotency-Key", key)
            contentType = type
            content = bytes
        }

    private fun localJwt() = jwt().jwt { token -> token.subject(USER_SUBJECT) }

    /** A test-only route: no production route takes raw bytes yet. */
    @TestConfiguration(proxyBeanMethods = false)
    class RawRoute {
        @Bean
        fun testRawBodyRoute() = RawBodyRoute("POST", RAW_PATTERN, MAX_BYTES)

        @Bean
        fun testRawPutRoute() = RawBodyRoute("PUT", RAW_PATTERN, MAX_BYTES)

        @RestController
        class Controller {
            @PostMapping(RAW_PATTERN, version = ApiPaths.VERSION)
            @IdempotentMutation(IdempotencyScopeKind.TENANT)
            fun upload(
                @RequestBody bytes: ByteArray,
            ) = Receipt(bytes.size, sha256(bytes))

            @PutMapping(RAW_PATTERN, version = ApiPaths.VERSION)
            @IdempotentMutation(IdempotencyScopeKind.TENANT)
            fun replace(
                @RequestBody bytes: ByteArray,
            ) = Receipt(bytes.size, sha256(bytes))
        }
    }

    data class Receipt(
        val size: Int,
        val sha256: String,
    )

    private companion object {
        const val USER_SUBJECT = "11111111-1111-1111-1111-111111111111"
        const val ORGANISATION_ID = "22222222-2222-2222-2222-222222222222"
    }
}

private fun sha256(bytes: ByteArray): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
