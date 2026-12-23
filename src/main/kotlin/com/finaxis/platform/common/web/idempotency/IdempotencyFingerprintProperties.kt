package com.finaxis.platform.common.web.idempotency

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * The deployment secret that keys the idempotency request fingerprint (ADR 0062 P11).
 *
 * A request body can hold an identifier with little entropy, such as a phone number, so a plain
 * digest of it stored in `api_idempotency_record` could be searched by anyone who can read the
 * table. An HMAC under a key outside the database cannot.
 *
 * There is **no default in the `production` profile**, so production does not start without one.
 * The checks run here and not as constraint annotations because a binding violation report prints
 * the rejected value.
 */
@ConfigurationProperties(prefix = "finaxis.api.idempotency")
class IdempotencyFingerprintProperties(
    val fingerprintSecret: String = "",
) {
    init {
        require(
            fingerprintSecret.isNotBlank() &&
                !fingerprintSecret.startsWith(UNRESOLVED_PLACEHOLDER) &&
                fingerprintSecret.length >= MINIMUM_SECRET_LENGTH,
        ) {
            "finaxis.api.idempotency.fingerprint-secret " +
                "(FINAXIS_API_IDEMPOTENCY_FINGERPRINT_SECRET) must be set to at least " +
                "$MINIMUM_SECRET_LENGTH characters"
        }
    }

    /** The shortest secret accepted. */
    companion object {
        /** Thirty-two characters: a full HMAC-SHA256 block of key material. */
        const val MINIMUM_SECRET_LENGTH: Int = 32

        /** How an unset `${NAME}` placeholder binds: a dollar sign and a brace. */
        private const val UNRESOLVED_PLACEHOLDER = "\u0024{"
    }
}
