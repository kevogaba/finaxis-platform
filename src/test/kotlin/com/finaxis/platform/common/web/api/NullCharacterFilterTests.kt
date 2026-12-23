package com.finaxis.platform.common.web.api

import com.finaxis.platform.common.web.idempotency.BoundedContentCachingRequestWrapper
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What the U+0000 refusal refuses and what it lets through unchanged. */
class NullCharacterFilterTests {
    private val problemWriter: ApiProblemWriter = mock()
    private val codec: ApiJsonCodec =
        mock<ApiJsonCodec>().also {
            whenever(it.mapper).thenReturn(JsonMapper.builder().build())
        }
    private val filter = NullCharacterFilter(codec, problemWriter)

    @Test
    fun `a map key, a nested value and a JSON suffix type are refused`() {
        refused("""{"a$ESCAPE":1}""")
        refused("""{"parameters":[{"value":{"nested":["x$ESCAPE"]}}]}""")
        refused("""{"a":"$ESCAPE"}""", "application/merge-patch+json")
    }

    @Test
    fun `an escaped backslash, another content type and malformed JSON pass through`() {
        passes("""{"a":"\$ESCAPE"}""")
        passes("a\u0000b", "application/octet-stream")
        passes("""{"a":""")
        passes("""{"a":"plain"}""", null)
    }

    @Test
    fun `an escaped percent in a query passes and an encoded null does not`() {
        val passing = MockHttpServletRequest("GET", "/api/v1/tenant/roles")
        passing.queryString = "q=a%2500b"
        assertNotNull(run(passing))

        val refused = MockHttpServletRequest("GET", "/api/v1/tenant/roles")
        refused.queryString = "q=a%00b"
        assertNull(run(refused))
        verify(problemWriter).write(
            any(),
            any(),
            eq(HttpStatus.BAD_REQUEST),
            eq("invalid_parameter"),
            any(),
            anyOrNull(),
        )
    }

    private fun refused(
        body: String,
        contentType: String = "application/json",
    ) {
        assertNull(run(mutation(body, contentType)), body)
    }

    private fun passes(
        body: String,
        contentType: String? = "application/json",
    ) {
        assertNotNull(run(mutation(body, contentType)), body)
    }

    private fun mutation(
        body: String,
        contentType: String?,
    ): BoundedContentCachingRequestWrapper {
        val request = MockHttpServletRequest("POST", "/api/v1/members")
        request.contentType = contentType
        request.setContent(body.toByteArray())
        val wrapped = BoundedContentCachingRequestWrapper(request, MAX_BYTES)
        wrapped.setAttribute(IdempotencyKeyFilter.IDEMPOTENCY_REQUEST_ATTRIBUTE, wrapped)
        return wrapped
    }

    /** The request the chain received, or null when the filter refused. */
    private fun run(request: HttpServletRequest): Any? {
        val chain = MockFilterChain()
        filter.doFilter(request, MockHttpServletResponse(), chain)
        return chain.request
    }

    private companion object {
        /** U+0000 as a JSON client escapes it. */
        const val ESCAPE = "\\u0000"
        const val MAX_BYTES = 10_000
    }
}
