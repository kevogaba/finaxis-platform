package com.finaxis.platform.iam.adapter.inbound.security

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated

/**
 * Cross-origin request policy for the servlet API.
 *
 * CORS remains disabled unless explicitly enabled so deployments must opt in to every allowed
 * browser origin.
 */
@ConfigurationProperties(prefix = "finaxis.security.cors")
@Validated
data class CorsProperties(
    val enabled: Boolean = false,
    val allowedOrigins: List<String> = emptyList(),
    val allowedMethods: List<String> = DEFAULT_ALLOWED_METHODS,
    val allowedHeaders: List<String> = DEFAULT_ALLOWED_HEADERS,
    val exposedHeaders: List<String> = DEFAULT_EXPOSED_HEADERS,
    val allowCredentials: Boolean = false,
) {
    /**
     * Conservative browser request defaults used after CORS has been explicitly enabled.
     */
    companion object {
        private val DEFAULT_ALLOWED_METHODS =
            listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        private val DEFAULT_ALLOWED_HEADERS =
            listOf(
                "Authorization",
                "Content-Type",
                "X-Request-Id",
                "X-Active-Organisation-Context",
                "Idempotency-Key",
            )
        private val DEFAULT_EXPOSED_HEADERS =
            listOf("Idempotency-Key", "Idempotency-Replayed")
    }
}

/**
 * HTTP response header policy for browser-facing endpoints.
 */
@ConfigurationProperties(prefix = "finaxis.security.headers")
@Validated
data class SecurityHeadersProperties(
    val hstsEnabled: Boolean = false,
    val contentSecurityPolicy: String = "",
)

/**
 * Which parts of the API documentation surface (the OpenAPI document and the Scalar UI) a request
 * may reach, and whether it may do so without authentication.
 *
 * springdoc and Scalar themselves stay registered in every profile; these three switches are
 * enforced at the always-registered `SecurityConfiguration.securityFilterChain` bean instead,
 * because Spring AOT freezes a `@ConditionalOnProperty` bean when the image is built and a
 * container's environment could then not turn the documentation on or off (see
 * `docs/superpowers/specs/2026-09-06-production-readiness-coolify-deployment-design.md`). A
 * switch therefore takes effect at the next container start, with no rebuild.
 *
 * - [enabled]: the OpenAPI document (`/v3/api-docs`, and `/swagger-ui`, which springdoc keeps
 *   off) is served. When false, no caller reaches them, whatever it presents.
 * - [scalarEnabled]: the Scalar UI (`/scalar`) is served. Scalar loads the document, so it is
 *   served only while [enabled] is too.
 * - [publicAccessEnabled]: what is served needs no authentication. A browser cannot send a bearer
 *   token to open a page, so the Scalar UI renders only while this is true.
 *
 * Production defaults all three to `false` and turns them on together with one variable
 * (`docs/security/production-hardening.md`, "Documentation and required secret").
 */
@ConfigurationProperties(prefix = "finaxis.security.api-docs")
@Validated
data class ApiDocsProperties(
    val enabled: Boolean = true,
    val scalarEnabled: Boolean = true,
    val publicAccessEnabled: Boolean = true,
) {
    /** Whether the Scalar UI is served at all: it needs the document it renders. */
    val scalarServed: Boolean get() = enabled && scalarEnabled

    /** Whether the Scalar page is served to an unauthenticated browser, which needs its own CSP. */
    val scalarServedPublicly: Boolean get() = scalarServed && publicAccessEnabled
}

/**
 * Which direct peers may forward the client's address, scheme, host and port (#185, #256).
 *
 * `trusted-proxies` lists the reverse proxies in front of the application, each an IPv4 or IPv6
 * address or a CIDR range. It governs Tomcat's `RemoteIpValve` ([TrustedProxyValveCustomizer]),
 * so `getRemoteAddr()` (the access log, the anonymous rate-limit key), the scheme, host and port
 * of URLs built from a request and HSTS, and the audit address ([ClientIpResolver]). Empty by
 * default: then no forwarded header is believed and the peer is the client. A deployment behind a
 * proxy must list it, or all of these are the proxy connection's. An entry that is not an address
 * or a range, or a range of every address (`/0`), fails startup (see [IpRange]).
 */
@ConfigurationProperties(prefix = "finaxis.security.client-ip")
data class ClientIpProperties(
    val trustedProxies: List<String> = emptyList(),
) {
    /** The parsed entries; parsing them at binding time is what refuses a bad entry at startup. */
    val trustedRanges: List<IpRange> = trustedProxies.map(IpRange::parse)
}
