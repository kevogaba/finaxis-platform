package com.finaxis.platform.common.web.api

import com.finaxis.platform.common.web.idempotency.BoundedContentCachingRequestWrapper
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken

/**
 * Refuses the U+0000 character in request text with a `400`. PostgreSQL stores it in neither
 * `text` nor `jsonb`, so it would otherwise fail a write as a `500`.
 *
 * It runs after the security chain and the idempotency body capture, and before MVC, so nothing
 * unauthenticated is read and no idempotency record is made. A JSON mutation body is parsed and
 * every property name and string value checked (searching the text would refuse the legal
 * `\\u0000`); a body that does not parse is left for MVC to refuse as before. A query is refused
 * when it holds `%00`. A path or header carrying the character is already refused by the servlet
 * firewall. No byte is rewritten and the value is never echoed or logged.
 */
class NullCharacterFilter(
    private val apiJsonCodec: ApiJsonCodec,
    private val problemWriter: ApiProblemWriter,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        when {
            request.queryString?.contains(ENCODED_NULL) == true -> {
                refuse(request, response, "invalid_parameter")
            }

            jsonBodyHoldsNull(request) -> {
                refuse(request, response, "invalid_json")
            }

            else -> {
                filterChain.doFilter(request, response)
            }
        }
    }

    private fun refuse(
        request: HttpServletRequest,
        response: HttpServletResponse,
        code: String,
    ) {
        problemWriter.write(
            request,
            response,
            HttpStatus.BAD_REQUEST,
            code,
            "Text must not contain the U+0000 character.",
        )
    }

    private fun jsonBodyHoldsNull(request: HttpServletRequest): Boolean {
        val body =
            request.getAttribute(IdempotencyKeyFilter.IDEMPOTENCY_REQUEST_ATTRIBUTE)
                as? BoundedContentCachingRequestWrapper
        if (body == null || !isJson(request.contentType)) return false
        return try {
            apiJsonCodec.mapper.createParser(body.contentAsByteArray).use(::holdsNull)
        } catch (_: JacksonException) {
            false
        }
    }

    private fun holdsNull(parser: JsonParser): Boolean {
        while (true) {
            val text =
                when (parser.nextToken()) {
                    null -> return false
                    JsonToken.PROPERTY_NAME -> parser.currentName()
                    JsonToken.VALUE_STRING -> parser.string
                    else -> continue
                }
            if (NULL_CHARACTER in text) return true
        }
    }

    private fun isJson(contentType: String?): Boolean {
        val type =
            try {
                contentType?.let(MediaType::parseMediaType) ?: return false
            } catch (_: InvalidMediaTypeException) {
                return false
            }
        return type.type == "application" &&
            (type.subtype == "json" || type.subtype.endsWith("+json"))
    }

    private companion object {
        const val ENCODED_NULL = "%00"
        const val NULL_CHARACTER = '\u0000'
    }
}

/** Registers the U+0000 refusal right after the idempotency body capture (order 0). */
@Configuration(proxyBeanMethods = false)
class NullCharacterFilterConfiguration {
    /** Creates the refusal of U+0000 in JSON bodies and queries. */
    @Bean
    fun nullCharacterFilterRegistration(
        apiJsonCodec: ApiJsonCodec,
        problemWriter: ApiProblemWriter,
    ): FilterRegistrationBean<NullCharacterFilter> =
        FilterRegistrationBean(NullCharacterFilter(apiJsonCodec, problemWriter)).apply {
            order = 1
        }
}
