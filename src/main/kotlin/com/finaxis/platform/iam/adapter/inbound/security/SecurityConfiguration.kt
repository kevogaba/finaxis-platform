package com.finaxis.platform.iam.adapter.inbound.security

import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.CorrelationContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.web.api.ApiDocsJsonAliasConfiguration
import com.finaxis.platform.common.web.api.ApiProblemFactory
import com.finaxis.platform.common.web.api.ApiProblemWriter
import com.finaxis.platform.common.web.api.DeniedAccessAuditor
import com.finaxis.platform.common.web.ratelimit.RateLimitFilter
import com.finaxis.platform.iam.application.authorization.EffectivePermissionResolver
import com.finaxis.platform.iam.application.context.ActiveOrganisationContext
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.iam.application.port.outbound.AppPrincipalLookup
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.OrganisationStatus
import com.finaxis.platform.iam.domain.allowsLogin
import com.finaxis.platform.lifecycle.UserFirstLoginActivation
import io.micrometer.observation.ObservationRegistry
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.server.ServerHttpResponse
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.authentication.AuthenticationServiceException
import org.springframework.security.authentication.InsufficientAuthenticationException
import org.springframework.security.config.ObjectPostProcessor
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.annotation.web.configurers.SessionManagementConfigurer
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.server.resource.BearerTokenErrorCodes
import org.springframework.security.oauth2.server.resource.BearerTokenErrors
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationConverter
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.AccessDeniedHandler
import org.springframework.security.web.authentication.WebAuthenticationDetails
import org.springframework.security.web.firewall.CompositeRequestRejectedHandler
import org.springframework.security.web.firewall.ObservationMarkingRequestRejectedHandler
import org.springframework.security.web.firewall.RequestRejectedException
import org.springframework.security.web.firewall.RequestRejectedHandler
import org.springframework.security.web.header.HeaderWriter
import org.springframework.security.web.header.writers.CacheControlHeadersWriter
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter
import org.springframework.security.web.header.writers.HstsHeaderWriter
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy
import org.springframework.security.web.header.writers.XContentTypeOptionsHeaderWriter
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter
import org.springframework.stereotype.Service
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.DefaultCorsProcessor
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Spring Security MVC configuration for Keycloak JWT authentication.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class SecurityConfiguration(
    private val activeOrganisationFilter: ActiveOrganisationContextFilter,
    private val rateLimitFilter: ObjectProvider<RateLimitFilter>,
    private val corsProperties: CorsProperties,
    private val securityHeadersProperties: SecurityHeadersProperties,
    private val apiDocsProperties: ApiDocsProperties,
    private val problemWriter: ApiProblemWriter,
    private val deniedAccessAuditor: DeniedAccessAuditor,
    private val protectedResourceProperties: ProtectedResourceProperties,
    private val resourceServerProperties: OAuth2ResourceServerProperties,
) {
    /**
     * Builds the servlet security filter chain for JWT authentication and method security.
     */
    @Bean
    // requestMatchers only offers a vararg API; the array is copied once at startup.
    @Suppress("SpreadOperator")
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        http
            // See docs/security/production-hardening.md: JWTs authenticate every request; the
            // Redis session carries active-organisation context only, never authentication.
            .csrf { csrf -> csrf.disable() }
            .cors { cors -> cors.configurationSource(corsConfigurationSource()) }
            .headers { headers ->
                headers
                    .contentTypeOptions { }
                    .frameOptions { frameOptions -> frameOptions.deny() }
                    .referrerPolicy { policy ->
                        policy.policy(ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN)
                    }.httpStrictTransportSecurity { hsts ->
                        if (!securityHeadersProperties.hstsEnabled) {
                            hsts.disable()
                        }
                    }
                securityHeadersProperties.contentSecurityPolicy
                    .takeIf(String::isNotBlank)
                    ?.let { configuredContentSecurityPolicy ->
                        // A configured CSP this strict (production's default is `default-src
                        // 'none'`) blocks Scalar outright: its HTML loads a same-origin JS bundle
                        // fine under 'self', but also carries an inline
                        // `<script>Scalar.createApiReference(...)</script>` initializer with no
                        // nonce hook (see ScalarHtmlRenderer in com.scalar.maven:scalar-core) and
                        // fetches the OpenAPI document itself, which default-src 'none' also
                        // blocks. Exposing the docs publicly therefore trades the operator's
                        // configured CSP for one scoped to what Scalar needs, everywhere - not
                        // just on `/scalar/**` - which is the honest cost of "docs are public" and
                        // is why this is documented in production-hardening.md rather than done
                        // silently.
                        val contentSecurityPolicy =
                            if (apiDocsProperties.scalarServedPublicly) {
                                DOCS_CONTENT_SECURITY_POLICY
                            } else {
                                configuredContentSecurityPolicy
                            }
                        headers.contentSecurityPolicy { csp ->
                            csp.policyDirectives(contentSecurityPolicy)
                        }
                    }
            }.sessionManagement(::storeNoCaller)
            .authorizeHttpRequests { requests ->
                // An empty vararg is not a matcher (Spring Security refuses it), so the refusal is
                // registered only when some documentation path is switched off.
                unservedDocsPaths().takeIf(List<String>::isNotEmpty)?.let { unserved ->
                    requests.requestMatchers(*unserved.toTypedArray()).denyAll()
                }
                requests
                    .requestMatchers(*publicPaths().toTypedArray())
                    .permitAll()
                    .anyRequest()
                    .authenticated()
            }.oauth2ResourceServer { resourceServer ->
                // The bearer filter calls this entry point itself when a presented JWT is invalid
                // or expired, bypassing exceptionHandling's one below, so it needs its own.
                resourceServer
                    .authenticationEntryPoint(ApiBearerTokenEntryPoint(problemWriter))
                    .withObjectPostProcessor(answerUnavailableKeys())
                    .authenticationConverter(sessionlessBearerTokens())
                    .jwt { }
                    // The public, unversioned RFC 9728 document the 401 challenge's
                    // resource_metadata points at, served ahead of bearer authentication and the
                    // rate limiter (#253): see docs/security/production-hardening.md.
                    .protectedResourceMetadata { metadata ->
                        metadata.protectedResourceMetadataCustomizer(
                            ProtectedResourceMetadataCustomizer.from(
                                protectedResourceProperties,
                                resourceServerProperties,
                            ),
                        )
                    }
            }.exceptionHandling { exceptions ->
                exceptions
                    .authenticationEntryPoint(ApiAuthenticationEntryPoint(problemWriter))
                    .accessDeniedHandler(ApiAccessDeniedHandler(problemWriter, deniedAccessAuditor))
            }.addFilterAfter(activeOrganisationFilter, BearerTokenAuthenticationFilter::class.java)
        return http.withRateLimitFilter().build()
    }

    /**
     * Spring Security never stores or reads a caller in the session: every request authenticates
     * with its own token. Any policy but this one stores the caller there. `AuthController` still
     * keeps the chosen organisation in a session of its own.
     */
    private fun storeNoCaller(sessions: SessionManagementConfigurer<HttpSecurity>) {
        sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
    }

    /**
     * Reads the bearer token without looking up the session, which Spring Security's default does
     * only to note its id: a request that names its organisation needs no session, so it must not
     * fail while the session store is down (ADR 0063, decision 15).
     */
    private fun sessionlessBearerTokens() =
        BearerTokenAuthenticationConverter().apply {
            setAuthenticationDetailsSource { WebAuthenticationDetails(it.remoteAddr, null) }
        }

    /**
     * A token that could not be checked, because Keycloak's signing keys are unavailable, is not
     * an invalid token: it gets a `503`, where Spring Security's own handler lets the exception
     * escape as a `500`. Everything else goes to the entry point as before.
     */
    private fun answerUnavailableKeys(): ObjectPostProcessor<BearerTokenAuthenticationFilter> {
        val rejected = ApiBearerTokenEntryPoint(problemWriter)
        return object : ObjectPostProcessor<BearerTokenAuthenticationFilter> {
            override fun <O : BearerTokenAuthenticationFilter> postProcess(filter: O): O =
                filter.apply {
                    setAuthenticationFailureHandler { request, response, failure ->
                        if (failure is AuthenticationServiceException) {
                            problemWriter.writeUnavailable(request, response)
                        } else {
                            rejected.commence(request, response, failure)
                        }
                    }
                }
        }
    }

    /**
     * Adds the rate-limit filter after the organisation context. The filter is a bean only while
     * `finaxis.rate-limit.enabled` is true (see `RateLimitConfiguration`), so with the limiter off
     * it is not in the chain at all.
     */
    private fun HttpSecurity.withRateLimitFilter(): HttpSecurity =
        apply {
            rateLimitFilter.ifAvailable?.let { filter ->
                addFilterAfter(filter, ActiveOrganisationContextFilter::class.java)
            }
        }

    /**
     * Paths reachable without authentication: `/actuator/health` always (Coolify's deploy health
     * check), plus the documentation that is both served and public. A served path that is not
     * public falls through to `anyRequest().authenticated()`; one that is not served is refused by
     * [unservedDocsPaths] before this list is consulted.
     */
    private fun publicPaths(): List<String> =
        buildList {
            add("/actuator/health/**")
            if (apiDocsProperties.publicAccessEnabled) {
                if (apiDocsProperties.enabled) {
                    addAll(DOCUMENT_PATHS)
                    add("/swagger-ui/**")
                }
                if (apiDocsProperties.scalarServed) add("/scalar/**")
            }
        }

    /**
     * Documentation paths no caller may reach, authenticated or not, because the switch for them
     * is off ([ApiDocsProperties]). Refusing here, in the layer this repository owns, is what makes
     * the switch a start-up setting under AOT rather than a build-time one.
     */
    private fun unservedDocsPaths(): List<String> =
        buildList {
            if (!apiDocsProperties.enabled) {
                addAll(DOCUMENT_PATHS)
                add("/swagger-ui/**")
            }
            if (!apiDocsProperties.scalarServed) add("/scalar/**")
        }

    /**
     * Answers a request the firewall refuses with the public problem contract. Spring Security
     * uses this bean in place of its default, so the default's observation marking is kept here.
     */
    @Bean
    fun requestRejectedHandler(
        observationRegistry: ObjectProvider<ObservationRegistry>,
        corsConfigurationSource: CorsConfigurationSource,
    ): RequestRejectedHandler =
        CompositeRequestRejectedHandler(
            ObservationMarkingRequestRejectedHandler(
                observationRegistry.getIfAvailable { ObservationRegistry.NOOP },
            ),
            ApiRequestRejectedHandler(
                problemWriter,
                securityHeadersProperties.hstsEnabled,
                corsConfigurationSource,
            ),
        )

    /**
     * Provides no registered CORS mapping until a deployment explicitly enables one.
     */
    @Bean
    fun corsConfigurationSource(): CorsConfigurationSource =
        UrlBasedCorsConfigurationSource().also { source ->
            if (corsProperties.enabled) {
                source.registerCorsConfiguration(
                    "/**",
                    CorsConfiguration().apply {
                        allowedOrigins = corsProperties.allowedOrigins
                        allowedMethods = corsProperties.allowedMethods
                        allowedHeaders = corsProperties.allowedHeaders
                        exposedHeaders = corsProperties.exposedHeaders
                        allowCredentials = corsProperties.allowCredentials
                    },
                )
            }
        }

    private companion object {
        // The document in both representations: springdoc serves `/v3/api-docs.yaml` beside
        // `/v3/api-docs` and its sub-paths, and the `/**` pattern matches neither `.yaml` nor the
        // `.json` alias ApiDocsJsonAliasConfiguration adds.
        val DOCUMENT_PATHS =
            listOf(
                "/v3/api-docs",
                "/v3/api-docs/**",
                "/v3/api-docs.yaml",
                ApiDocsJsonAliasConfiguration.DOCUMENT_JSON_ALIAS,
            )

        // 'unsafe-inline' on script-src and style-src is required for Scalar's own HTML - not a
        // choice this codebase gets to avoid, see the comment where this constant is used.
        const val DOCS_CONTENT_SECURITY_POLICY =
            "default-src 'none'; script-src 'self' 'unsafe-inline'; " +
                "style-src 'self' 'unsafe-inline'; connect-src 'self'; " +
                "img-src 'self' data:; font-src 'self' data:"
    }
}

/**
 * Writes unauthenticated Spring Security failures (no bearer token) through the public API problem
 * contract, with the RFC 6750 section 3 challenge for a request that carried no credentials: a
 * bare `WWW-Authenticate: Bearer` plus the `resource_metadata` Spring adds, and no error code.
 */
class ApiAuthenticationEntryPoint(
    private val problemWriter: ApiProblemWriter,
) : AuthenticationEntryPoint {
    private val challenge = BearerTokenAuthenticationEntryPoint()

    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException,
    ) {
        // A fresh non-OAuth2 exception, whatever arrived, so the challenge never names an error.
        challenge.commence(request, response, InsufficientAuthenticationException(NO_TOKEN))
        problemWriter.write(
            request,
            response,
            HttpStatus.UNAUTHORIZED,
            "authentication_required",
            "Authentication is required.",
        )
    }

    private companion object {
        const val NO_TOKEN = "No bearer token."
    }
}

/**
 * Writes a rejected bearer token (malformed, expired, bad signature) as the public problem
 * contract. Keeps Spring's RFC 6750 `WWW-Authenticate` challenge, `error="invalid_token"`
 * included, but with the fixed [INVALID_TOKEN_DESCRIPTION] in place of the decoder's message
 * (which names expiry instants and claims), then adds the same `application/problem+json` body
 * and `X-Request-Id` as every other `401`.
 */
class ApiBearerTokenEntryPoint(
    private val problemWriter: ApiProblemWriter,
) : AuthenticationEntryPoint {
    private val challenge = BearerTokenAuthenticationEntryPoint()

    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException,
    ) {
        challenge.commence(request, response, withFixedDescription(authException))
        // The challenge chose its own status (401 for an invalid token, 400 for an
        // `invalid_request` such as two tokens at once, reachable only if query or form tokens
        // are enabled on the resolver, which they are not); the body follows it.
        val status = HttpStatus.resolve(response.status) ?: HttpStatus.UNAUTHORIZED
        if (status == HttpStatus.UNAUTHORIZED) {
            problemWriter.write(
                request,
                response,
                status,
                "authentication_required",
                "Authentication is required.",
            )
        } else {
            problemWriter.write(request, response, status, "invalid_request", "Malformed request.")
        }
    }

    private fun withFixedDescription(exception: AuthenticationException): AuthenticationException =
        if (
            exception is OAuth2AuthenticationException &&
            exception.error.errorCode == BearerTokenErrorCodes.INVALID_TOKEN
        ) {
            OAuth2AuthenticationException(BearerTokenErrors.invalidToken(INVALID_TOKEN_DESCRIPTION))
        } else {
            exception
        }

    /** The public, fixed wording of a rejected token's challenge. */
    companion object {
        /** The only `error_description` an `invalid_token` challenge carries. */
        const val INVALID_TOKEN_DESCRIPTION = "The access token is invalid or has expired."
    }
}

/** Writes unauthorized Spring Security failures through the public API problem contract. */
class ApiAccessDeniedHandler(
    private val problemWriter: ApiProblemWriter,
    private val deniedAccessAuditor: DeniedAccessAuditor? = null,
) : AccessDeniedHandler {
    override fun handle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        accessDeniedException: AccessDeniedException,
    ) {
        deniedAccessAuditor?.securityDenial(request, "access_denied")
        problemWriter.write(
            request,
            response,
            HttpStatus.FORBIDDEN,
            "access_denied",
            "Access is denied.",
        )
    }
}

/**
 * Writes a request Spring Security's firewall refuses (a header value carrying CR or LF or a C1
 * control, an unnormalised path) as the public `400` problem `request_rejected`, instead of an
 * empty `400`. The body names nothing from the request: its `instance` is the fixed [INSTANCE],
 * never the request URI (for a refused path, the URI is the refused value), and it carries only
 * the resolved request id, which is generated whenever the client's `X-Request-Id` is the value
 * that was refused.
 *
 * A path is refused before `HeaderWriterFilter` runs, so the browser-hardening headers it would
 * have written are written here: `nosniff`, `no-store`, `DENY` framing, the referrer policy, a
 * fixed [CONTENT_SECURITY_POLICY] (the body is JSON and never needs to load anything) and HSTS on
 * a secure request when [hstsEnabled]. A header already present is left as it is. For the same
 * reason `CorsFilter` never ran, so the configured policy is applied here through the same
 * [corsConfigurationSource] and Spring's processor, as `IdempotencyKeyFilter` does for its early
 * errors: an allowed origin gets its `Access-Control-*` headers, any other origin none, and the
 * answer stays this problem (never the processor's own `403`).
 *
 * The firewall checks a header value when it is read, so a rejection can arrive after the
 * controller wrote its response (the access log reads `Referer` last). A committed response is
 * left exactly as it is, with one message-free `WARN` naming the request id; an uncommitted one
 * has its buffered body discarded first, so the client never receives the original body with a
 * problem appended.
 */
class ApiRequestRejectedHandler(
    private val problemWriter: ApiProblemWriter,
    hstsEnabled: Boolean = false,
    private val corsConfigurationSource: CorsConfigurationSource? = null,
) : RequestRejectedHandler {
    private val logger = LoggerFactory.getLogger(javaClass)

    private val headerWriters: List<HeaderWriter> =
        listOfNotNull(
            XContentTypeOptionsHeaderWriter(),
            CacheControlHeadersWriter(),
            XFrameOptionsHeaderWriter(XFrameOptionsHeaderWriter.XFrameOptionsMode.DENY),
            ReferrerPolicyHeaderWriter(ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN),
            ContentSecurityPolicyHeaderWriter(CONTENT_SECURITY_POLICY),
            HstsHeaderWriter().takeIf { hstsEnabled },
        )

    override fun handle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        requestRejectedException: RequestRejectedException,
    ) {
        // The status line and part of the body are already on the wire: nothing written now
        // could make the response a problem, only a corrupt one. The observation is marked, and
        // this line (never the exception's message, which holds the refused value) stands in
        // for the access-log line the rejection cost.
        if (response.isCommitted) {
            logger.warn(
                "Firewall refused request {} after its response was committed; left as written",
                ApiProblemFactory.requestId(request),
            )
            return
        }
        response.resetBuffer()
        headerWriters.forEach { writer -> writer.writeHeaders(request, response) }
        corsConfigurationSource?.getCorsConfiguration(request)?.let { configuration ->
            RejectionCorsProcessor.processRequest(configuration, request, response)
        }
        problemWriter.write(
            request,
            response,
            HttpStatus.BAD_REQUEST,
            "request_rejected",
            "The request was rejected.",
            instance = INSTANCE,
        )
    }

    /** The fixed values a rejected request's problem carries in place of anything it sent. */
    companion object {
        /** The problem's `instance`: RFC 9457 allows any URI, and this one names nothing. */
        const val INSTANCE = "about:blank"

        /** Lets the problem load nothing and be framed nowhere. */
        const val CONTENT_SECURITY_POLICY = "default-src 'none'; frame-ancestors 'none'"
    }
}

/**
 * Spring's CORS processor without its own refusal: an origin outside the list (or a malformed one)
 * gets no CORS headers, and the rejection's `400` problem is still written instead of `403`.
 */
private object RejectionCorsProcessor : DefaultCorsProcessor() {
    override fun rejectRequest(response: ServerHttpResponse) {
        // Nothing: the caller writes the request_rejected problem whatever the origin.
    }
}

/**
 * Loads the application principal for a verified Keycloak subject and active tenant context.
 */
@Service
class AppPrincipalLoader(
    private val principalLookup: AppPrincipalLookup,
    private val resolver: EffectivePermissionResolver,
    private val userFirstLoginActivation: UserFirstLoginActivation,
) {
    /**
     * Loads the application principal for a matching Keycloak subject and tenant context.
     */
    fun load(
        keycloakSubject: String,
        context: ActiveOrganisationContext,
    ): AppPrincipal? =
        principalLookup
            .findPrincipalUserByKeycloakSubject(keycloakSubject)
            ?.takeIf { it.id == context.userId }
            ?.let { user ->
                principalLookup
                    .findPrincipalMembershipById(context.membershipId)
                    ?.takeIf {
                        it.userId == user.id && it.organisationId == context.organisationId
                    }?.takeIf {
                        user.status.allowsLogin() &&
                            it.status == MembershipStatus.ACTIVE
                    }?.takeIf {
                        principalLookup.organisationStatus(it.organisationId) ==
                            OrganisationStatus.ACTIVE
                    }?.takeIf { membership ->
                        context.branchId?.let { branchId ->
                            principalLookup.hasActiveAssignedBranch(
                                membership.id,
                                membership.organisationId,
                                branchId,
                            )
                        } ?: true
                    }?.let { membership ->
                        userFirstLoginActivation.activateOnFirstLogin(
                            user.id,
                            membership.organisationId,
                        )
                        AppPrincipal(
                            userId = user.id,
                            keycloakSubject = user.keycloakSubject,
                            organisationId = membership.organisationId,
                            membershipId = membership.id,
                            branchId = context.branchId,
                            email = user.email,
                            fullName = user.fullName,
                            permissions =
                                resolver.effectivePermissions(membership.id, context.branchId),
                        )
                    }
            }
}

/**
 * Servlet filter that upgrades Keycloak JWT authentication to an application principal when
 * context exists.
 */
@Service
class ActiveOrganisationContextFilter(
    private val contextResolver: ActiveOrganisationContextResolver,
    private val principalLoader: AppPrincipalLoader,
    private val problemWriter: ApiProblemWriter,
    private val clientIpResolver: ClientIpResolver,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val jwtResolved = resolveJwtAuthentication(request, response)
        if (jwtResolved) {
            installRequestContext(request) { filterChain.doFilter(request, response) }
        }
    }

    private fun resolveJwtAuthentication(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean =
        (SecurityContextHolder.getContext().authentication as? JwtAuthenticationToken)
            ?.let { authentication -> resolveActiveContext(authentication, request, response) }
            ?: true

    private fun resolveActiveContext(
        authentication: JwtAuthenticationToken,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean {
        val resolution = contextResolver.resolve(request)
        if (resolution.unavailable) {
            // Going on without the tenant would refuse a caller who is allowed: say try again.
            problemWriter.writeUnavailable(request, response)
            return false
        }
        return resolution.failureMessage?.let { forbidden(request, response) }
            ?: resolution.context?.let { activate(it, authentication, request, response) }
            ?: true
    }

    private fun activate(
        context: ActiveOrganisationContext,
        authentication: JwtAuthenticationToken,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean =
        authentication.token.subject?.let { subject ->
            // Loading runs the first-login activation, which writes audit rows before the
            // principal's own context exists: make the request metadata ambient for it.
            RequestContexts
                .with(requestMetadata(request)) { principalLoader.load(subject, context) }
                ?.let { principal ->
                    SecurityContextHolder.getContext().authentication =
                        AppPrincipalAuthenticationToken(principal)
                    true
                }
        } ?: forbidden(request, response)

    private fun installRequestContext(
        request: HttpServletRequest,
        action: () -> Unit,
    ) {
        val principal =
            (SecurityContextHolder.getContext().authentication as? AppPrincipalAuthenticationToken)
                ?.principal
        if (principal == null) {
            RequestContexts.clear()
            try {
                action()
            } finally {
                RequestContexts.clear()
            }
            return
        }
        RequestContexts.with(requestContext(principal, request), action)
    }

    private fun requestContext(
        principal: AppPrincipal,
        request: HttpServletRequest,
    ): RequestContext {
        // The platform's request id is whatever ApiProblemFactory resolves - the client header
        // when one was sent and passes ClientRequestIds, otherwise a generated id cached on the
        // request attribute. Resolving it here (rather than reading the raw header) is what makes
        // the id recorded on a posting the same one returned in the response header, the access
        // log, and any problem document,
        // including for the majority of callers that send no X-Request-Id at all. This filter runs
        // inside the security chain and therefore before HttpAccessLogFilter, so this call is
        // usually the one that generates the id; the attribute cache stops a second one appearing.
        return requestMetadata(request).copy(
            tenant = TenantContext(principal.organisationId),
            branch = principal.branchId?.let(::BranchContext),
            actor =
                ActorContext(
                    principal.userId,
                    principal.keycloakSubject,
                    principal.fullName,
                    principal.email,
                ),
        )
    }

    /**
     * The request's own metadata only (ids, user agent, client address): no tenant or actor, so
     * nothing is claimed for a caller whose principal has not been verified yet.
     */
    private fun requestMetadata(request: HttpServletRequest): RequestContext {
        // The correlation id resolves like the request id (#252): the client's X-Correlation-Id
        // only if ClientRequestIds accepts it, otherwise this request id, never the raw header.
        val requestId = ApiProblemFactory.requestId(request)
        return RequestContext(
            correlation =
                CorrelationContext(requestId, ApiProblemFactory.correlationId(request)),
            userAgent = request.getHeader(USER_AGENT_HEADER),
            clientIp = clientIpResolver.resolve(request),
        )
    }

    private fun forbidden(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Boolean {
        problemWriter.writeForbiddenTenantContext(request, response)
        return false
    }

    private companion object {
        const val USER_AGENT_HEADER = "User-Agent"
    }
}
