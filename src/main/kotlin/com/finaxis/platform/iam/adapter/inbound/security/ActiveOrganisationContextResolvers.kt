package com.finaxis.platform.iam.adapter.inbound.security

import com.finaxis.platform.iam.application.context.ActiveOrganisationContext
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service

/**
 * Result of resolving the active tenant context from an HTTP request.
 */
data class ActiveOrganisationContextResolution(
    val context: ActiveOrganisationContext? = null,
    val failureMessage: String? = null,
    /** The session store did not answer, so whether there is a context is unknown. */
    val unavailable: Boolean = false,
)

/**
 * Inbound security adapter contract for resolving active tenant context.
 */
interface ActiveOrganisationContextResolver {
    /**
     * Resolves the active tenant context from the current servlet request.
     */
    fun resolve(request: HttpServletRequest): ActiveOrganisationContextResolution
}

/**
 * Resolves tenant context from the explicit headless-client header.
 */
@Service
class HeaderActiveOrganisationContextResolver(
    private val contextService: ActiveOrganisationContextService,
) : ActiveOrganisationContextResolver {
    override fun resolve(request: HttpServletRequest): ActiveOrganisationContextResolution {
        val token = request.getHeader(ActiveOrganisationContextService.HEADER)
        if (token.isNullOrBlank()) {
            return ActiveOrganisationContextResolution()
        }

        return contextService.verify(token)?.let(::ActiveOrganisationContextResolution)
            ?: ActiveOrganisationContextResolution(
                failureMessage = "Invalid active organisation context header",
            )
    }
}

/**
 * Resolves tenant context from the Redis-backed browser HTTP session.
 */
@Service
class SessionActiveOrganisationContextResolver : ActiveOrganisationContextResolver {
    override fun resolve(request: HttpServletRequest): ActiveOrganisationContextResolution {
        val session =
            try {
                request.getSession(false)
            } catch (failure: DataAccessException) {
                logger.warn("The session store is unavailable: {}", failure.javaClass.simpleName)
                return ActiveOrganisationContextResolution(unavailable = true)
            }
        return ActiveOrganisationContextResolution(
            session?.getAttribute(ATTRIBUTE) as? ActiveOrganisationContext,
        )
    }

    /**
     * Session attribute names used by the browser context flow.
     */
    companion object {
        const val ATTRIBUTE = "iam.activeOrganisationContext"
        private val logger =
            LoggerFactory.getLogger(SessionActiveOrganisationContextResolver::class.java)
    }
}

/**
 * Resolves request context with strict transport precedence: header first,
 * session second, and invalid headers fail closed.
 */
@Primary
@Service
class CompositeActiveOrganisationContextResolver(
    private val headerResolver: HeaderActiveOrganisationContextResolver,
    private val sessionResolver: SessionActiveOrganisationContextResolver,
) : ActiveOrganisationContextResolver {
    override fun resolve(request: HttpServletRequest): ActiveOrganisationContextResolution {
        val headerResolution = headerResolver.resolve(request)
        if (headerResolution.failureMessage != null || headerResolution.context != null) {
            return headerResolution
        }
        return sessionResolver.resolve(request)
    }
}
