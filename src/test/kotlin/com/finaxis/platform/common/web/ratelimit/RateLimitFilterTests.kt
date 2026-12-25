package com.finaxis.platform.common.web.ratelimit

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.ApiProblemWriter
import com.finaxis.platform.iam.application.context.AppPrincipal
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RateLimitFilterTests {
    private val properties =
        RateLimitProperties(
            policies =
                testPolicies(
                    platformRead = RateLimitPolicy(1, 1, Duration.ofMinutes(1)),
                    tenantRead = RateLimitPolicy(2, 2, Duration.ofMinutes(1)),
                    unmatched = RateLimitPolicy(2, 2, Duration.ofMinutes(1)),
                ),
            paths =
                RateLimitPathProperties(
                    rules =
                        listOf(
                            RateLimitPathRule(
                                "GET",
                                "/api/v1/auth/me",
                                RateLimitPolicyId.PLATFORM_READ,
                            ),
                            RateLimitPathRule(
                                "GET",
                                "/api/v1/**",
                                RateLimitPolicyId.TENANT_READ,
                            ),
                        ),
                ),
        )
    private val limiter = InMemoryRateLimiterService(properties)
    private val filter =
        RateLimitFilter(
            properties = properties,
            keyResolver = RateLimitKeyResolver(),
            rateLimiter = limiter,
            clock = Clock.fixed(Instant.parse("2026-07-06T08:00:00Z"), ZoneOffset.UTC),
            problemWriter = ApiProblemWriter(ApiProblemFactory(), ApiJsonCodec()),
        )

    @AfterTest
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `anonymous requests use anonymous limit and return rate headers`() {
        val first = performRequest("/api/v1/auth/me")
        val second = performRequest("/api/v1/auth/me")

        assertEquals(200, first.status)
        assertEquals(429, second.status)
        assertEquals("1", second.getHeader("RateLimit-Limit"))
        assertEquals("0", second.getHeader("RateLimit-Remaining"))
        assertTrue(!second.getHeader("Retry-After").isNullOrBlank())
        assertProblem(second, "rate_limit_exceeded", "request-123")
    }

    @Test
    fun `authenticated requests use authenticated principal key`() {
        SecurityContextHolder.getContext().authentication =
            com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
                    keycloakSubject = "subject",
                    organisationId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
                    membershipId = uuidV7(),
                    branchId = null,
                    email = "user@example.com",
                    fullName = "User",
                    permissions = emptySet(),
                ),
            )

        assertEquals(200, performRequest("/api/v1/records").status)
        assertEquals(200, performRequest("/api/v1/records").status)
        assertEquals(429, performRequest("/api/v1/records").status)
    }

    @Test
    fun `excluded paths are not rate limited`() {
        assertEquals(200, performRequest("/actuator/health").status)
        assertEquals(200, performRequest("/actuator/health").status)
    }

    @Test
    fun `the real scalar docs UI path is excluded from rate limiting`() {
        // Regression test: the excluded-paths default previously listed "/docs/**", but the
        // Scalar starter's actual default UI path is "/scalar" - "/docs" was never a real route,
        // so the exclusion silently protected nothing and every request to the real docs UI path
        // fell through to the "no rate-limit policy configured" rejection instead.
        assertEquals(200, performRequest("/scalar").status)
        assertEquals(200, performRequest("/scalar").status)
    }

    @Test
    fun `unavailable limiter returns shared problem when fail closed`() {
        val unavailable =
            RateLimitFilter(
                properties = properties.copy(failOpen = false),
                keyResolver = RateLimitKeyResolver(),
                rateLimiter =
                    RateLimiterService { _, _ ->
                        throw RateLimitUnavailableException(IllegalStateException("redis"))
                    },
                clock = Clock.systemUTC(),
                problemWriter = ApiProblemWriter(ApiProblemFactory(), ApiJsonCodec()),
            )
        val request = MockHttpServletRequest("GET", "/api/v1/auth/me")
        request.addHeader("X-Request-Id", "request-123")
        val response = MockHttpServletResponse()

        unavailable.doFilter(request, response, MockFilterChain())

        assertProblem(response, "rate_limiter_unavailable", "request-123")
    }

    @Test
    fun `distributed key includes named policy tenant and authenticated identity`() {
        val principal =
            AppPrincipal(
                userId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
                keycloakSubject = "subject",
                organisationId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
                membershipId = uuidV7(),
                branchId = null,
                email = "user@example.com",
                fullName = "User",
                permissions = emptySet(),
            )
        SecurityContextHolder.getContext().authentication =
            com.finaxis.platform.iam.application.context
                .AppPrincipalAuthenticationToken(principal)

        val identity =
            RateLimitKeyResolver().resolve(
                MockHttpServletRequest("GET", "/api/v1/records"),
                properties,
            )

        assertEquals(RateLimitPolicyId.TENANT_READ, identity.policyId)
        assertEquals(
            "rate-limit:tenant-read:auth:${principal.organisationId}:${principal.userId}",
            identity.key,
        )
    }

    @ParameterizedTest
    @MethodSource("policyRoutes")
    fun `ordered allowlist selects every named policy`(
        method: String,
        path: String,
        expected: RateLimitPolicyId,
    ) {
        val resolution =
            RateLimitKeyResolver().resolve(
                MockHttpServletRequest(method, path),
                RateLimitProperties(),
            )

        val identity = resolution
        assertEquals(expected, identity.policyId)
    }

    @ParameterizedTest
    @MethodSource("auditRoutes")
    fun `the audit export has its own policy and its siblings keep the read policy`(
        method: String,
        path: String,
        expected: RateLimitPolicyId,
    ) {
        val identity =
            RateLimitKeyResolver().resolve(
                MockHttpServletRequest(method, path),
                RateLimitProperties(),
            )

        assertEquals(expected, identity.policyId)
    }

    @ParameterizedTest
    @MethodSource("accountingRoutes")
    fun `the accounting reports and journal search have their own policy`(
        method: String,
        path: String,
        expected: RateLimitPolicyId,
    ) {
        val identity =
            RateLimitKeyResolver().resolve(
                MockHttpServletRequest(method, path),
                RateLimitProperties(),
            )

        assertEquals(expected, identity.policyId)
    }

    @Test
    fun `specific auth selection rule wins before platform command catch all`() {
        val identity =
            RateLimitKeyResolver().resolve(
                MockHttpServletRequest("POST", "/api/v1/auth/select-organisation"),
                RateLimitProperties(),
            )

        assertEquals(RateLimitPolicyId.AUTH_SELECTION, identity.policyId)
    }

    @Test
    fun `a request no rule names is bounded by the unmatched policy, then routed`() {
        val statuses =
            (1..3).map {
                val chain = MockFilterChain()
                val response = MockHttpServletResponse()
                val request = MockHttpServletRequest("TRACE", "/api/v1/records")
                request.addHeader("X-Request-Id", "request-123")
                filter.doFilter(request, response, chain)
                response.status to (chain.request != null)
            }

        assertEquals(listOf(200 to true, 200 to true), statuses.take(2))
        assertEquals(429, statuses.last().first)
        assertEquals(false, statuses.last().second)
    }

    @Test
    fun `a HEAD request is charged to its GET rule, not to unmatched`() {
        val resolver = RateLimitKeyResolver()

        fun policyOf(
            method: String,
            path: String,
        ) = resolver.resolve(MockHttpServletRequest(method, path), RateLimitProperties()).policyId

        val export = "/api/v1/accounting/reports/trial-balance/export"
        assertEquals(RateLimitPolicyId.TENANT_EXPORT, policyOf("HEAD", export))
        assertEquals(policyOf("GET", export), policyOf("HEAD", export))
        assertEquals(policyOf("GET", "/api/v1/branches"), policyOf("HEAD", "/api/v1/branches"))
        assertEquals(RateLimitPolicyId.UNMATCHED, policyOf("HEAD", "/nope"))
    }

    @Test
    fun `an unmatched request resolves to the unmatched policy`() {
        val identity =
            RateLimitKeyResolver().resolve(
                MockHttpServletRequest("GET", "/nope"),
                RateLimitProperties(),
            )

        assertEquals(RateLimitPolicyId.UNMATCHED, identity.policyId)
        assertTrue(identity.key.startsWith("rate-limit:unmatched:anon:"))
    }

    @Test
    fun `options request bypasses business rate limiting`() {
        val response = MockHttpServletResponse()

        filter.doFilter(
            MockHttpServletRequest("OPTIONS", "/api/v1/records"),
            response,
            MockFilterChain(),
        )

        assertEquals(200, response.status)
    }

    private fun performRequest(path: String): MockHttpServletResponse {
        val request = MockHttpServletRequest("GET", path)
        request.addHeader("X-Request-Id", "request-123")
        request.remoteAddr = "203.0.113.10"
        val response = MockHttpServletResponse()
        filter.doFilter(request, response, MockFilterChain())
        return response
    }

    private fun assertProblem(
        response: MockHttpServletResponse,
        code: String,
        requestId: String,
    ) {
        assertEquals(429, response.status)
        assertTrue(requireNotNull(response.contentType).startsWith("application/problem+json"))
        assertEquals(requestId, response.getHeader("X-Request-Id"))
        assertTrue(response.contentAsString.contains("\"code\":\"$code\""))
        assertTrue(response.contentAsString.contains("\"request_id\":\"$requestId\""))
    }

    companion object {
        @JvmStatic
        fun auditRoutes() =
            listOf(
                Arguments.of(
                    "GET",
                    "/api/v1/tenant/audit-events/export",
                    RateLimitPolicyId.TENANT_EXPORT,
                ),
                Arguments.of("GET", "/api/v1/tenant/audit-events", RateLimitPolicyId.TENANT_READ),
                Arguments.of(
                    "GET",
                    "/api/v1/tenant/audit-events/00000000-0000-7000-8000-000000000001",
                    RateLimitPolicyId.TENANT_READ,
                ),
                Arguments.of(
                    "POST",
                    "/api/v1/tenant/audit-events/export",
                    RateLimitPolicyId.TENANT_COMMAND,
                ),
            )

        @JvmStatic
        fun accountingRoutes() =
            listOf(
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/reports/trial-balance/export",
                    RateLimitPolicyId.TENANT_EXPORT,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/reports/trial-balance",
                    RateLimitPolicyId.ACCOUNTING_REPORT,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/reports/gl-accounts/" +
                        "00000000-0000-7000-8000-000000000001/ledger",
                    RateLimitPolicyId.ACCOUNTING_REPORT,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/reports/cash-flow-statement",
                    RateLimitPolicyId.ACCOUNTING_REPORT,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/reports/changes-in-equity",
                    RateLimitPolicyId.ACCOUNTING_REPORT,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/journals",
                    RateLimitPolicyId.ACCOUNTING_REPORT,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/journals/00000000-0000-7000-8000-000000000001",
                    RateLimitPolicyId.TENANT_READ,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/journals/by-number/42",
                    RateLimitPolicyId.TENANT_READ,
                ),
                Arguments.of(
                    "GET",
                    "/api/v1/accounting/gl-accounts",
                    RateLimitPolicyId.TENANT_READ,
                ),
                Arguments.of(
                    "POST",
                    "/api/v1/accounting/journals/00000000-0000-7000-8000-000000000001/reversal",
                    RateLimitPolicyId.TENANT_COMMAND,
                ),
            )

        private const val DATA_EXPORT = "/api/v1/data-subject-requests/1/export"

        private fun memberRoutes() =
            listOf(
                Arguments.of("POST", "/api/v1/members/search", RateLimitPolicyId.MEMBER_SEARCH),
                Arguments.of(
                    "POST",
                    "/api/v1/members/00000000-0000-7000-8000-000000000001/identifiers/" +
                        "00000000-0000-7000-8000-000000000002/verifications",
                    RateLimitPolicyId.MEMBER_VERIFICATION,
                ),
                Arguments.of(
                    "POST",
                    "/api/v1/members/a/changes",
                    RateLimitPolicyId.MEMBER_CHANGE_PROPOSAL,
                ),
                Arguments.of(
                    "POST",
                    "/api/v1/members/a/changes/b/withdraw",
                    RateLimitPolicyId.TENANT_COMMAND,
                ),
                Arguments.of(
                    "POST",
                    "/api/v1/members/a/acknowledgements/b/confirm",
                    RateLimitPolicyId.MEMBER_ACKNOWLEDGEMENT_CODE,
                ),
                Arguments.of("GET", DATA_EXPORT, RateLimitPolicyId.MEMBER_DATA_EXPORT),
                Arguments.of("GET", DOCUMENT, RateLimitPolicyId.MEMBER_DOCUMENT_CONTENT),
                Arguments.of("POST", "/api/v1/members", RateLimitPolicyId.TENANT_COMMAND),
            )

        @JvmStatic
        fun policyRoutes() =
            listOf(
                Arguments.of(
                    "POST",
                    "/api/v1/auth/select-branch",
                    RateLimitPolicyId.AUTH_SELECTION,
                ),
                Arguments.of("GET", "/api/v1/auth/me", RateLimitPolicyId.PLATFORM_READ),
                Arguments.of("POST", "/api/v1/auth/refresh", RateLimitPolicyId.PLATFORM_COMMAND),
                Arguments.of("PUT", "/api/v1/auth/profile", RateLimitPolicyId.PLATFORM_COMMAND),
                Arguments.of("PATCH", "/api/v1/auth/profile", RateLimitPolicyId.PLATFORM_COMMAND),
                Arguments.of("DELETE", "/api/v1/auth/session", RateLimitPolicyId.PLATFORM_COMMAND),
                Arguments.of(
                    "GET",
                    "/api/v1/platform/tenants",
                    RateLimitPolicyId.PLATFORM_READ,
                ),
                Arguments.of(
                    "POST",
                    "/api/v1/platform/tenants",
                    RateLimitPolicyId.PLATFORM_COMMAND,
                ),
                Arguments.of(
                    "PUT",
                    "/api/v1/platform/tenants/tenant-1",
                    RateLimitPolicyId.PLATFORM_COMMAND,
                ),
                Arguments.of(
                    "PATCH",
                    "/api/v1/platform/tenants/tenant-1",
                    RateLimitPolicyId.PLATFORM_COMMAND,
                ),
                Arguments.of(
                    "DELETE",
                    "/api/v1/platform/users/user-1",
                    RateLimitPolicyId.PLATFORM_COMMAND,
                ),
                Arguments.of("GET", "/api/v1/platform/users", RateLimitPolicyId.PLATFORM_READ),
                Arguments.of(
                    "GET",
                    "/api/v1/platform/users/user-1",
                    RateLimitPolicyId.PLATFORM_READ,
                ),
                Arguments.of("GET", "/api/v1/records", RateLimitPolicyId.TENANT_READ),
                Arguments.of("POST", "/api/v1/records", RateLimitPolicyId.TENANT_COMMAND),
                Arguments.of("PUT", "/api/v1/records/1", RateLimitPolicyId.TENANT_COMMAND),
                Arguments.of("PATCH", "/api/v1/records/1", RateLimitPolicyId.TENANT_COMMAND),
                Arguments.of("DELETE", "/api/v1/records/1", RateLimitPolicyId.TENANT_COMMAND),
            ) + memberRoutes()
    }
}

private const val DOCUMENT = "/api/v1/members/a/documents/b/content"

private fun testPolicies(
    platformRead: RateLimitPolicy = RateLimitPolicy(),
    tenantRead: RateLimitPolicy = RateLimitPolicy(),
    unmatched: RateLimitPolicy = RateLimitPolicy(),
): Map<RateLimitPolicyId, RateLimitPolicy> =
    mapOf(
        RateLimitPolicyId.AUTH_SELECTION to RateLimitPolicy(),
        RateLimitPolicyId.PLATFORM_READ to platformRead,
        RateLimitPolicyId.PLATFORM_COMMAND to RateLimitPolicy(),
        RateLimitPolicyId.TENANT_READ to tenantRead,
        RateLimitPolicyId.TENANT_COMMAND to RateLimitPolicy(),
        RateLimitPolicyId.TENANT_EXPORT to RateLimitPolicy(),
        RateLimitPolicyId.ACCOUNTING_REPORT to RateLimitPolicy(),
        RateLimitPolicyId.MEMBER_SEARCH to RateLimitPolicy(),
        RateLimitPolicyId.MEMBER_VERIFICATION to RateLimitPolicy(),
        RateLimitPolicyId.MEMBER_CHANGE_PROPOSAL to RateLimitPolicy(),
        RateLimitPolicyId.MEMBER_ACKNOWLEDGEMENT_CODE to RateLimitPolicy(),
        RateLimitPolicyId.MEMBER_DATA_EXPORT to RateLimitPolicy(),
        RateLimitPolicyId.MEMBER_DOCUMENT_CONTENT to RateLimitPolicy(),
        RateLimitPolicyId.UNMATCHED to unmatched,
    )
