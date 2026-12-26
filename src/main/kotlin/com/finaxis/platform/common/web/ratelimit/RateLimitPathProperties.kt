package com.finaxis.platform.common.web.ratelimit

/**
 * Path matching configuration for application-wide rate limiting.
 */
data class RateLimitPathProperties(
    val enabled: Boolean = true,
    val excluded: List<String> =
        listOf(
            "/actuator/health/**",
            "/error",
            "/scalar/**",
            "/v3/api-docs/**",
            "/swagger-ui/**",
        ),
    val rules: List<RateLimitPathRule> = defaultRateLimitPathRules(),
)

/** Allowlisted HTTP method and path mapping to a named rate-limit policy. */
data class RateLimitPathRule(
    val method: String,
    val path: String,
    val policy: RateLimitPolicyId,
)

// First match wins, and the two lists keep their order.
private fun defaultRateLimitPathRules(): List<RateLimitPathRule> =
    authAndPlatformRules() + tenantReadRules() + tenantWriteRules()

private fun authAndPlatformRules(): List<RateLimitPathRule> =
    listOf(
        RateLimitPathRule(
            "POST",
            "/api/v1/auth/select-organisation",
            RateLimitPolicyId.AUTH_SELECTION,
        ),
        RateLimitPathRule(
            "POST",
            "/api/v1/auth/select-branch",
            RateLimitPolicyId.AUTH_SELECTION,
        ),
        RateLimitPathRule("GET", "/api/v1/auth/**", RateLimitPolicyId.PLATFORM_READ),
        RateLimitPathRule("POST", "/api/v1/auth/**", RateLimitPolicyId.PLATFORM_COMMAND),
        RateLimitPathRule("PUT", "/api/v1/auth/**", RateLimitPolicyId.PLATFORM_COMMAND),
        RateLimitPathRule("PATCH", "/api/v1/auth/**", RateLimitPolicyId.PLATFORM_COMMAND),
        RateLimitPathRule("DELETE", "/api/v1/auth/**", RateLimitPolicyId.PLATFORM_COMMAND),
        RateLimitPathRule("GET", "/api/v1/platform/**", RateLimitPolicyId.PLATFORM_READ),
        RateLimitPathRule("POST", "/api/v1/platform/**", RateLimitPolicyId.PLATFORM_COMMAND),
        RateLimitPathRule("PUT", "/api/v1/platform/**", RateLimitPolicyId.PLATFORM_COMMAND),
        RateLimitPathRule("PATCH", "/api/v1/platform/**", RateLimitPolicyId.PLATFORM_COMMAND),
        RateLimitPathRule("DELETE", "/api/v1/platform/**", RateLimitPolicyId.PLATFORM_COMMAND),
    )

private fun tenantReadRules(): List<RateLimitPathRule> =
    listOf(
        // First match wins: the export's own, tighter policy must precede the catch-all read.
        RateLimitPathRule(
            "GET",
            "/api/v1/tenant/audit-events/export",
            RateLimitPolicyId.TENANT_EXPORT,
        ),
        // The accounting trial-balance export shares the export policy (ADR 0051, owner decision
        // Q4) and must precede the `/reports/**` rule below.
        RateLimitPathRule(
            "GET",
            "/api/v1/accounting/reports/trial-balance/export",
            RateLimitPolicyId.TENANT_EXPORT,
        ),
        // The accounting reports and the journal search (ADR 0051 decision 12). The exact
        // `/journals` path is the search only: a journal's detail, number and lineage stay reads.
        RateLimitPathRule(
            "GET",
            "/api/v1/accounting/reports/**",
            RateLimitPolicyId.ACCOUNTING_REPORT,
        ),
        RateLimitPathRule(
            "GET",
            "/api/v1/accounting/journals",
            RateLimitPolicyId.ACCOUNTING_REPORT,
        ),
        RateLimitPathRule(
            "GET",
            "/api/v1/data-subject-requests/*/export",
            RateLimitPolicyId.MEMBER_DATA_EXPORT,
        ),
        // A member's document file is read and decrypted on each request (#543).
        RateLimitPathRule(
            "GET",
            "/api/v1/members/*/documents/*/content",
            RateLimitPolicyId.MEMBER_DOCUMENT_CONTENT,
        ),
        RateLimitPathRule(
            "GET",
            "/api/v1/members/*/changes/*/documents/*/content",
            RateLimitPolicyId.MEMBER_DOCUMENT_CONTENT,
        ),
        RateLimitPathRule("GET", "/api/v1/**", RateLimitPolicyId.TENANT_READ),
    )

private fun tenantWriteRules(): List<RateLimitPathRule> =
    listOf(
        // A read sent as a POST (`@BodyCarriedRead`), so it precedes the command catch-all.
        RateLimitPathRule("POST", "/api/v1/members/search", RateLimitPolicyId.MEMBER_SEARCH),
        // A check compares a typed number with the stored one, so it has a cap of its own.
        RateLimitPathRule(
            "POST",
            "/api/v1/members/*/identifiers/*/verifications",
            RateLimitPolicyId.MEMBER_VERIFICATION,
        ),
        // A proposal answers whether it equals what is held, masked values included.
        RateLimitPathRule(
            "POST",
            "/api/v1/members/*/changes",
            RateLimitPolicyId.MEMBER_CHANGE_PROPOSAL,
        ),
        RateLimitPathRule(
            "POST",
            "/api/v1/members/*/changes/*/approve",
            RateLimitPolicyId.MEMBER_VERIFICATION,
        ),
        RateLimitPathRule(
            "POST",
            "/api/v1/members/*/acknowledgements/*/confirm",
            RateLimitPolicyId.MEMBER_ACKNOWLEDGEMENT_CODE,
        ),
        RateLimitPathRule("POST", "/api/v1/**", RateLimitPolicyId.TENANT_COMMAND),
        RateLimitPathRule("PUT", "/api/v1/**", RateLimitPolicyId.TENANT_COMMAND),
        RateLimitPathRule("PATCH", "/api/v1/**", RateLimitPolicyId.TENANT_COMMAND),
        RateLimitPathRule("DELETE", "/api/v1/**", RateLimitPolicyId.TENANT_COMMAND),
    )
