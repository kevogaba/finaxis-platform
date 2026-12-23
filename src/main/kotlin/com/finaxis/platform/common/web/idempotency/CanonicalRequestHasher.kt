package com.finaxis.platform.common.web.idempotency

import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ApiJsonCodec
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Creates stable request fingerprints without persisting raw request bodies. */
@Component
class CanonicalRequestHasher(
    private val apiJsonCodec: ApiJsonCodec,
    private val properties: IdempotencyProperties,
    private val rawBodyRoutes: RawBodyRoutes,
    fingerprintProperties: IdempotencyFingerprintProperties,
) {
    private val key =
        SecretKeySpec(
            fingerprintProperties.fingerprintSecret.toByteArray(StandardCharsets.UTF_8),
            HMAC_ALGORITHM,
        )

    /**
     * Hashes authenticated actor, method, normalized path, sorted query, and the body: canonical
     * JSON, or on a [RawBodyRoute] the content type and the SHA-256 of the bytes. The request
     * hash is an HMAC-SHA256 under the deployment's [IdempotencyFingerprintProperties] secret.
     */
    fun fingerprint(request: HttpServletRequest): IdempotencyRequestFingerprint {
        val authentication =
            SecurityContextHolder.getContext().authentication
                ?: error("Authenticated actor is required for idempotent mutations")
        val actorIdentity =
            (
                (authentication.principal as? IdempotencyActorPrincipal)?.idempotencySubject
                    ?: authentication.name
            ).takeIf(String::isNotBlank)
                ?: error("Authenticated actor is required for idempotent mutations")
        val method = request.method.uppercase()
        val normalizedPath = normalizePath(request.requestURI)
        val canonical =
            listOf(
                actorIdentity,
                method,
                normalizedPath,
                canonicalQuery(request.queryString),
                canonicalBody(request),
            ).joinToString("\n")
        return IdempotencyRequestFingerprint(
            actorFingerprint = sha256(actorIdentity),
            method = method,
            normalizedPath = normalizedPath,
            requestHash = hmac(canonical),
        )
    }

    private fun canonicalBody(request: HttpServletRequest): String {
        val wrapper =
            request as? BoundedContentCachingRequestWrapper
                ?: error("Mutation request was not prepared for idempotency")
        val content = wrapper.contentAsByteArray
        val rawRoute = rawBodyRoutes.find(request)
        check(content.size <= (rawRoute?.maxBytes ?: properties.maxRequestBodyBytes))
        if (rawRoute != null) return "${request.contentType.orEmpty()}\n${sha256(content)}"
        if (content.isEmpty()) return ""
        val node = requireNotNull(apiJsonCodec.mapper.readTree(content))
        return canonicalJson(node)
    }

    private fun canonicalJson(node: tools.jackson.databind.JsonNode): String =
        when {
            node.isObject -> {
                node
                    .properties()
                    .asSequence()
                    .sortedBy(Map.Entry<String, tools.jackson.databind.JsonNode>::key)
                    .joinToString(prefix = "{", postfix = "}") { (name, value) ->
                        "${apiJsonCodec.mapper.writeValueAsString(name)}:${canonicalJson(value)}"
                    }
            }

            node.isArray -> {
                node.joinToString(prefix = "[", postfix = "]") { canonicalJson(it) }
            }

            else -> {
                node.toString()
            }
        }

    private fun canonicalQuery(query: String?): String {
        if (query == null) return ""
        val pairs =
            try {
                query
                    .split('&')
                    .map { pair ->
                        val parts = pair.split('=', limit = 2)
                        decode(parts[0]) to decode(parts.getOrElse(1) { "" })
                    }.sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            } catch (_: IllegalArgumentException) {
                throw InvalidRequestException(
                    code = "invalid_query_encoding",
                    safeDetail = "The query string contains invalid percent encoding.",
                )
            }
        return pairs.joinToString(prefix = "[", postfix = "]") { (name, value) ->
            val encodedName = apiJsonCodec.mapper.writeValueAsString(name)
            val encodedValue = apiJsonCodec.mapper.writeValueAsString(value)
            "[$encodedName,$encodedValue]"
        }
    }

    private fun normalizePath(path: String): String {
        val normalized = path.replace(REPEATED_SLASHES, "/")
        return normalized.removeSuffix("/").ifEmpty { "/" }
    }

    private fun decode(value: String): String = URLDecoder.decode(value, StandardCharsets.UTF_8)

    private fun hmac(value: String): String =
        Mac
            .getInstance(HMAC_ALGORITHM)
            .apply { init(key) }
            .doFinal(value.toByteArray(StandardCharsets.UTF_8))
            .toHex()

    private fun sha256(value: String): String = sha256(value.toByteArray(StandardCharsets.UTF_8))

    private fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val HMAC_ALGORITHM = "HmacSHA256"
        val REPEATED_SLASHES = Regex("/{2,}")
    }
}
