package com.finaxis.platform.common.web.idempotency

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Validated successful response representation that is safe for durable replay persistence. */
sealed interface SafeReplayResponse {
    val status: Int
    val headers: Map<String, String>
    val storedBody: String?

    /** Converts validated replay data back to the live response path. */
    fun toLive(): IdempotencyResponse
}

private class ValidatedSafeReplayResponse(
    override val status: Int,
    override val headers: Map<String, String>,
    override val storedBody: String?,
    private val hasBody: Boolean,
) : SafeReplayResponse {
    override fun toLive(): IdempotencyResponse =
        IdempotencyResponse(
            status = status,
            headers = headers,
            body = storedBody.takeIf { hasBody },
        )
}

/** Builds safe replay values from unrestricted live responses after strict validation. */
@Component
class SafeReplayResponseFactory(
    private val objectMapper: ObjectMapper,
    properties: IdempotencyProperties,
) {
    private val maxResponseBodyBytes = properties.maxResponseBodyBytes
    private val allowedHeaders =
        (STANDARD_SAFE_HEADERS + properties.safeDomainHeaders)
            .associateBy { it.lowercase(Locale.ROOT) }

    /** Validates one live successful response for durable persistence and exact replay. */
    fun fromLive(response: IdempotencyResponse): SafeReplayResponse {
        require(response.status in SUCCESS_STATUS_MINIMUM..SUCCESS_STATUS_MAXIMUM) {
            "Only successful responses can be replayed"
        }
        val body = response.body
        if (response.status == NO_CONTENT_STATUS) {
            require(body.isNullOrEmpty()) {
                "204 responses cannot contain a replay body"
            }
            return ValidatedSafeReplayResponse(
                response.status,
                sanitizeHeaders(response.headers),
                storedBody = null,
                hasBody = false,
            )
        }
        if (body.isNullOrEmpty()) {
            return ValidatedSafeReplayResponse(
                response.status,
                sanitizeHeaders(response.headers),
                storedBody = "",
                hasBody = false,
            )
        }
        require(body.toByteArray(StandardCharsets.UTF_8).size <= maxResponseBodyBytes) {
            "Replay response body exceeds the configured maximum size"
        }
        val parsed = parseJson(body)
        rejectProhibitedFields(parsed, exemptField = tenantSettingKeyField(parsed))
        return ValidatedSafeReplayResponse(
            response.status,
            sanitizeHeaders(response.headers),
            storedBody = body,
            hasBody = true,
        )
    }

    /** Revalidates a stored response before exposing it to the replay path. */
    internal fun fromStored(
        status: Int,
        headers: Map<String, String>,
        storedBody: String?,
    ): SafeReplayResponse {
        require((status == NO_CONTENT_STATUS) == (storedBody == null)) {
            "Stored replay body does not match its response status"
        }
        return fromLive(IdempotencyResponse(status, headers, storedBody))
    }

    private fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> =
        headers
            .mapNotNull { (name, value) ->
                allowedHeaders[name.lowercase(Locale.ROOT)]?.let { canonicalName ->
                    canonicalName to value
                }
            }.toMap()

    private fun parseJson(body: String): JsonNode =
        try {
            requireNotNull(objectMapper.readTree(body)) {
                "Replay response body must be valid JSON"
            }
        } catch (failure: JsonProcessingException) {
            throw IllegalArgumentException("Replay response body must be valid JSON", failure)
        }

    /**
     * Returns `key` only for a root object that is exactly a tenant-setting response, where `key`
     * names the setting (for example `base_currency`) rather than carrying a credential. Anything
     * else with a bare `key` keeps failing the sensitive-name rule.
     */
    private fun tenantSettingKeyField(root: JsonNode): String? =
        TENANT_SETTING_KEY_FIELD.takeIf {
            root.isObject &&
                root.properties().map { entry -> entry.key }.toSet() ==
                TENANT_SETTING_RESPONSE_FIELDS
        }

    private fun rejectProhibitedFields(
        node: JsonNode,
        exemptField: String? = null,
    ) {
        when {
            node.isObject -> {
                node.properties().forEach { (fieldName, value) ->
                    val named = fieldName == exemptField || namesTillSession(fieldName, value)
                    require(named || !containsProhibitedFieldName(fieldName)) {
                        "Replay response body contains a prohibited field"
                    }
                    // The keys of an `address` object are client-chosen free-form line labels
                    // (for example `pin_code`), not credentials, so they are not name-checked.
                    if (fieldName != ADDRESS_FIELD) rejectProhibitedFields(value)
                }
            }

            node.isArray -> {
                node.forEach(::rejectProhibitedFields)
            }
        }
    }

    /**
     * Whether a field is the identifier of a teller's till session: a record of a working day, not
     * a login session. Only a UUID or null passes, so nothing else can travel under that name.
     */
    private fun namesTillSession(
        fieldName: String,
        value: JsonNode,
    ): Boolean =
        fieldName == TILL_SESSION_FIELD &&
            (value.isNull || (value.isTextual && UUID_TEXT.matches(value.textValue())))

    private fun containsProhibitedFieldName(fieldName: String): Boolean {
        val tokens = fieldNameTokens(fieldName)
        return tokens.any(::isSensitiveToken) ||
            PROHIBITED_TOKEN_SEQUENCES.any { sequence ->
                tokens.windowed(sequence.size).any { it == sequence }
            }
    }

    private fun fieldNameTokens(fieldName: String): List<String> =
        fieldName
            .split(NON_ALPHANUMERIC)
            .filter(String::isNotBlank)
            .flatMap { segment ->
                listOf(segment) +
                    segment
                        .replace(CAMEL_CASE_BOUNDARY, "$1 $2")
                        .replace(ACRONYM_BOUNDARY, "$1 $2")
                        .split(' ')
            }.distinct()
            .map { it.lowercase(Locale.ROOT) }

    private fun isSensitiveToken(token: String): Boolean =
        SENSITIVE_TOKENS.any { sensitiveToken ->
            token == sensitiveToken || token == "${sensitiveToken}s"
        }

    private companion object {
        const val SUCCESS_STATUS_MINIMUM: Int = 200
        const val SUCCESS_STATUS_MAXIMUM: Int = 299
        const val NO_CONTENT_STATUS: Int = 204
        val STANDARD_SAFE_HEADERS: Set<String> = setOf("Location", "ETag")

        const val ADDRESS_FIELD = "address"
        const val TILL_SESSION_FIELD = "till_session_id"
        val UUID_TEXT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        const val TENANT_SETTING_KEY_FIELD = "key"
        val TENANT_SETTING_RESPONSE_FIELDS: Set<String> =
            setOf(
                "key",
                "value",
                "value_type",
                "sensitive",
                "platform_admin_only",
                "is_default",
                "label",
                "description",
                "group",
            )

        val CAMEL_CASE_BOUNDARY = Regex("([a-z0-9])([A-Z])")
        val ACRONYM_BOUNDARY = Regex("([A-Z]+)([A-Z][a-z])")
        val NON_ALPHANUMERIC = Regex("[^A-Za-z0-9]+")
        val SENSITIVE_TOKENS: Set<String> =
            setOf(
                "authorization",
                "auth",
                "cookie",
                "token",
                "password",
                "secret",
                "credential",
                "otp",
                "pin",
                "key",
                "session",
                "sessionid",
            )
        val PROHIBITED_TOKEN_SEQUENCES: Set<List<String>> =
            setOf(
                listOf("recovery", "code"),
                listOf("active", "org", "context"),
                listOf("active", "organisation", "context"),
            )
    }
}
