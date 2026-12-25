package com.finaxis.platform.common.web.ratelimit

import org.springframework.aot.hint.annotation.RegisterReflectionForBinding
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Typed configuration for distributed API rate limiting.
 *
 * Spring AOT registers the annotated properties type itself but not the types reached through
 * `paths`, so a native image binds `finaxis.rate-limit.paths.rules` against classes Kotlin
 * reflection cannot then load (`KotlinReflectionInternalError: Class not found`). Naming them here
 * keeps the registration next to the declaration that needs it.
 */
@ConfigurationProperties(prefix = "finaxis.rate-limit")
@RegisterReflectionForBinding(RateLimitPathProperties::class, RateLimitPathRule::class)
data class RateLimitProperties(
    val enabled: Boolean = true,
    val includeHeaders: Boolean = true,
    val failOpen: Boolean = true,
    /**
     * The command timeout of the rate limiter's own Redis connection: how long a request waits on
     * a Redis that stops answering before the limiter gives up (and fails open). Kept apart from
     * `spring.data.redis.timeout`, the cache's and the session's, because every API request waits
     * on this one; Spring Boot has no property for a second client's timeout.
     */
    val redisTimeout: Duration = Duration.ofSeconds(DEFAULT_REDIS_TIMEOUT_SECONDS),
    val policies: Map<RateLimitPolicyId, RateLimitPolicy> = defaultPolicies(),
    val paths: RateLimitPathProperties = RateLimitPathProperties(),
) {
    init {
        require(policies.keys == RateLimitPolicyId.entries.toSet()) {
            "Rate-limit policies must contain exactly the supported policy IDs"
        }
        require(!redisTimeout.isZero && !redisTimeout.isNegative) {
            "The rate limiter's Redis timeout must be positive"
        }
    }

    private companion object {
        const val DEFAULT_REDIS_TIMEOUT_SECONDS = 5L
    }
}

/** Closed set of externally configurable rate-limit policy identifiers. */
enum class RateLimitPolicyId(
    val externalId: String,
) {
    AUTH_SELECTION("auth-selection"),
    PLATFORM_READ("platform-read"),
    PLATFORM_COMMAND("platform-command"),
    TENANT_READ("tenant-read"),
    TENANT_COMMAND("tenant-command"),

    /** Bulk extraction of the tenant audit log (ADR 0039): tighter than an ordinary read. */
    TENANT_EXPORT("tenant-export"),

    /**
     * The accounting reports and the journal search (ADR 0051 decision 12): each is a bounded
     * ledger aggregate, dearer than an ordinary read, so a tenant's reads are capped well below
     * `tenant-read` without being export-tight.
     */
    ACCOUNTING_REPORT("accounting-report"),

    /**
     * The member search (#537): it confirms whether a whole identifier is registered, so it is
     * capped well below `tenant-read`. That slows guessing a masked identifier but does not
     * stop it.
     */
    MEMBER_SEARCH("member-search"),

    /**
     * The identity verification `POST` (#538): it answers whether a typed number matches the
     * stored one, so it is capped as the member search is, in a bucket of its own.
     */
    MEMBER_VERIFICATION("member-verification"),

    /**
     * A proposed change to an admitted member (#545): its answer tells whether a guessed value
     * equals a masked stored one, so it is capped as the member search is, in a bucket of its own.
     */
    MEMBER_CHANGE_PROPOSAL("member-change-proposal"),

    /**
     * The confirmation of a member's SMS code (#548b): a guess at six digits, so it is capped as
     * the member search is, in a bucket of its own, over the code's own limit of tries.
     */
    MEMBER_ACKNOWLEDGEMENT_CODE("member-acknowledgement-code"),

    /**
     * The export of a member's personal data (#542): every identifier in full, so a few a minute
     * is all an officer answering an access request needs.
     */
    MEMBER_DATA_EXPORT("member-data-export"),

    /**
     * The content of a member's document (#543): each request reads and decrypts a stored file,
     * so it is capped apart from `tenant-read`.
     */
    MEMBER_DOCUMENT_CONTENT("member-document-content"),

    /**
     * Any request that matches no path rule (an unknown path, `HEAD`, `TRACE`): bounded by its own
     * bucket rather than refused, so routing answers 404 or 405 and security 401 as usual.
     */
    UNMATCHED("unmatched"),
}

private fun defaultPolicies(): Map<RateLimitPolicyId, RateLimitPolicy> =
    mapOf(
        RateLimitPolicyId.AUTH_SELECTION to RateLimitPolicy(capacity = 20, refillTokens = 20),
        RateLimitPolicyId.PLATFORM_READ to RateLimitPolicy(capacity = 600, refillTokens = 600),
        RateLimitPolicyId.PLATFORM_COMMAND to RateLimitPolicy(capacity = 120, refillTokens = 120),
        RateLimitPolicyId.TENANT_READ to RateLimitPolicy(capacity = 600, refillTokens = 600),
        RateLimitPolicyId.TENANT_COMMAND to RateLimitPolicy(capacity = 120, refillTokens = 120),
        RateLimitPolicyId.TENANT_EXPORT to RateLimitPolicy(capacity = 5, refillTokens = 5),
        RateLimitPolicyId.ACCOUNTING_REPORT to RateLimitPolicy(capacity = 60, refillTokens = 60),
        RateLimitPolicyId.MEMBER_SEARCH to RateLimitPolicy(capacity = 30, refillTokens = 30),
        RateLimitPolicyId.MEMBER_VERIFICATION to
            RateLimitPolicy(capacity = 30, refillTokens = 30),
        RateLimitPolicyId.MEMBER_CHANGE_PROPOSAL to
            RateLimitPolicy(capacity = 30, refillTokens = 30),
        RateLimitPolicyId.MEMBER_ACKNOWLEDGEMENT_CODE to
            RateLimitPolicy(capacity = 30, refillTokens = 30),
        RateLimitPolicyId.MEMBER_DATA_EXPORT to
            RateLimitPolicy(capacity = 5, refillTokens = 5),
        RateLimitPolicyId.MEMBER_DOCUMENT_CONTENT to
            RateLimitPolicy(capacity = 120, refillTokens = 120),
        RateLimitPolicyId.UNMATCHED to RateLimitPolicy(capacity = 60, refillTokens = 60),
    )
