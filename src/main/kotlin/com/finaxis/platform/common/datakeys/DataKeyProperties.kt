package com.finaxis.platform.common.datakeys

import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated
import java.util.Base64

/**
 * The per-tenant data-key settings (#505, ADR 0060 D11, W6): the deployment key-encryption key
 * (KEK) that wraps every tenant's data key, and the bounds of the re-key, KEK re-wrap and
 * maintenance work.
 *
 * The KEK has **no default in the `production` profile** (`application-production.yaml` names the
 * environment variables and nothing after them, so a production start without one fails fast). The
 * shared `application.yaml` carries a recognisably local key, for development and tests only. A
 * retired KEK stays under [Kek.retired] until a KEK re-wrap reports nothing remaining, so the keys
 * it wrapped still open. Nothing here is a tenant's key: the tenant keys are stored wrapped, under
 * the KEK, and never read from configuration.
 *
 * Every field resolves from configuration, not from a bean. Spring Boot has no envelope-encryption
 * support and no property holds an application encryption key, so this is the one place a key is
 * configured (`docs/development/configuration-properties.md`). The port
 * ([KeyEncryptionKeys]) lets a KMS-backed adapter replace the configured one later without touching
 * a caller.
 */
@ConfigurationProperties(prefix = "finaxis.security.data-keys")
@Validated
data class DataKeyProperties(
    @field:Valid val kek: Kek,
    @field:Min(1)
    @field:Max(MAXIMUM_REKEY_BATCH_SIZE)
    val rekeyBatchSize: Int = DEFAULT_REKEY_BATCH_SIZE,
    @field:Min(1)
    @field:Max(MAXIMUM_REWRAP_BATCH_SIZE)
    val rewrapBatchSize: Int = DEFAULT_REWRAP_BATCH_SIZE,
    @field:Valid val maintenance: Maintenance = Maintenance(),
) {
    /**
     * The key-encryption key: the [currentId] and its [currentKey] wrap new keys, and each
     * [retired] entry (id to key) still unwraps the keys it wrapped.
     *
     * Both ids are lower-case letters and digits, so the environment variable
     * `FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<ID>` binds. Every key is base64 of exactly 32 bytes.
     *
     * The checks run in [init], so they apply on construction, both when Spring binds the class and
     * when code builds it. Binding runs the constructor before bean validation, so [init] refuses
     * a bad value first and the `@NotBlank` and `@Pattern` on [currentKey] are a backstop only:
     * they can fire for no value [init] accepts. They stay as the documented shape of the field.
     */
    data class Kek(
        @field:NotBlank
        val currentId: String,
        @field:NotBlank
        @field:Pattern(
            regexp = "^(?!\\$\\{).+$",
            message = "must resolve from configuration rather than an unresolved placeholder",
        )
        val currentKey: String,
        val retired: Map<String, String> = emptyMap(),
    ) {
        init {
            requireResolved(currentId, "currentId")
            requireResolved(currentKey, "currentKey")
            require(ID_PATTERN.matches(currentId)) {
                "finaxis.security.data-keys.kek: currentId must be 1 to 32 lower-case " +
                    "letters or digits"
            }
            decodeKeyEncryptionKey(currentKey, "currentKey").fill(0)
            retired.forEach { (id, key) ->
                requireResolved(key, "retired.$id")
                require(ID_PATTERN.matches(id)) {
                    "finaxis.security.data-keys.kek: a retired id must be 1 to 32 lower-case " +
                        "letters or digits"
                }
                require(id != currentId) {
                    "finaxis.security.data-keys.kek: a retired id may not be the current id"
                }
                decodeKeyEncryptionKey(key, "retired.$id").fill(0)
            }
        }

        /** Shows the ids only: the keys are never part of a string representation. */
        override fun toString(): String =
            "Kek(currentId=$currentId, currentKey=[redacted], retired=${retired.keys})"

        private companion object {
            val ID_PATTERN = Regex("^[a-z0-9]{1,32}$")
        }
    }

    /**
     * When the maintenance job runs (a six-field cron, like the other recurring jobs) and how many
     * tenants one run considers, so a deployment with many tenants spreads its key work over runs.
     */
    data class Maintenance(
        @field:NotBlank val schedule: String = DEFAULT_MAINTENANCE_SCHEDULE,
        @field:Min(1) val maxOrganisationsPerRun: Int = DEFAULT_MAINTENANCE_MAX_ORGANISATIONS,
    )

    /** The shipped bounds; the maxima keep one request or run bounded. */
    companion object {
        const val DEFAULT_REKEY_BATCH_SIZE: Int = 200
        const val MAXIMUM_REKEY_BATCH_SIZE: Long = 1000
        const val DEFAULT_REWRAP_BATCH_SIZE: Int = 500
        const val MAXIMUM_REWRAP_BATCH_SIZE: Long = 5000
        const val DEFAULT_MAINTENANCE_SCHEDULE: String = "0 20 * * * *"
        const val DEFAULT_MAINTENANCE_MAX_ORGANISATIONS: Int = 500
    }
}

/** The length, in bytes, of every key-encryption key and therefore of AES-256. */
internal const val KEY_ENCRYPTION_KEY_BYTES: Int = 32

/** The shape of a placeholder whose literal text is safe to echo: `${NAME}` and nothing else. */
private val PLACEHOLDER_SHAPE = Regex("^\\$\\{[A-Za-z0-9_.-]+\\}$")

/**
 * Refuses a value that is still an unresolved placeholder. A placeholder of the plain
 * `${NAME}` shape is echoed, so the operator sees the variable to set. Anything else that starts
 * with `${` is refused by field name only: it may carry a default or a key fragment, and the
 * refusal never repeats it. A resolved value cannot start with `$` (base64 has no `$`).
 */
internal fun requireResolved(
    value: String,
    field: String,
) {
    if (!(value.length >= 2 && value[0] == '$' && value[1] == '{')) return
    val named = if (PLACEHOLDER_SHAPE.matches(value)) ", not $value" else ""
    throw IllegalArgumentException(
        "finaxis.security.data-keys.kek: $field must resolve from configuration$named",
    )
}

/**
 * Decodes a configured key-encryption key, refusing anything that is not base64 of exactly 32
 * bytes. The refusal names the field, never the value. The caller owns the returned array and
 * zeroes it when done.
 */
internal fun decodeKeyEncryptionKey(
    value: String,
    field: String,
): ByteArray {
    requireResolved(value, field)
    val decoded = runCatching { Base64.getDecoder().decode(value) }.getOrNull()
    if (decoded == null || decoded.size != KEY_ENCRYPTION_KEY_BYTES) {
        decoded?.fill(0)
        throw IllegalArgumentException(
            "finaxis.security.data-keys.kek: $field must be 32 bytes of base64",
        )
    }
    return decoded
}
