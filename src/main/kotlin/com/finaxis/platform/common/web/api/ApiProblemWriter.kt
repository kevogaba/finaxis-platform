package com.finaxis.platform.common.web.api

import com.finaxis.platform.common.application.ServiceUnavailableException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component

/** Writes safe API problems from servlet filters that execute before MVC exception handling. */
@Component
class ApiProblemWriter(
    private val problemFactory: ApiProblemFactory,
    private val apiJsonCodec: ApiJsonCodec,
) {
    // Public API called with named arguments by filters and tests; kept as is.

    /**
     * Writes a safe RFC 9457 response for a failure outside MVC exception handling. [instance]
     * is the request path unless the caller must not echo it (a path the firewall refused).
     */
    @Suppress("LongParameterList")
    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        status: HttpStatus,
        code: String,
        detail: String,
        instance: String = request.requestURI,
    ) {
        val problem = problemFactory.problem(status, code, detail, request, instance = instance)
        response.status = problem.status
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.setHeader(ApiProblemFactory.REQUEST_ID_HEADER, problem.requestId)
        apiJsonCodec.mapper.writeValue(response.outputStream, problem)
    }

    /** Writes the stable response used when tenant context cannot be trusted or resolved. */
    fun writeForbiddenTenantContext(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        write(
            request,
            response,
            HttpStatus.FORBIDDEN,
            "invalid_active_tenant_context",
            "Active tenant context is invalid or unavailable.",
        )
    }

    /** Writes the answer to a request that failed only because something it needs is down. */
    fun writeUnavailable(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER)
        write(
            request,
            response,
            HttpStatus.SERVICE_UNAVAILABLE,
            "service_unavailable",
            "The service is temporarily unavailable. Try again shortly.",
        )
    }

    private companion object {
        val RETRY_AFTER =
            ServiceUnavailableException.DEFAULT_RETRY_AFTER
                .toSeconds()
                .toString()
    }
}
