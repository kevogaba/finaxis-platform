package com.finaxis.platform.accounting.config

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated
import java.time.Duration

/**
 * The key and lifetime of the general-ledger page cursor (BAL-04).
 *
 * The cursor carries the running balance the previous page closed at, so that a page never has to
 * re-derive it, and a client-supplied balance is a number the server would have to believe. Instead
 * the cursor is **sealed**: it carries an HMAC over everything in it, keyed by [secret], so the
 * only balance a page can resume from is one this service wrote for exactly this walk.
 *
 * [secret] has **no default in the `production` profile** (`application-production.yaml` names the
 * environment variable and nothing after it, so the application refuses to start without one), and
 * the shared `application.yaml` carries a recognisably local value for development and tests, the
 * same shape `finaxis.iam.active-organisation-context.secret` has. It is a key of its own rather
 * than a reuse of that one, so rotating either does not touch the other and a token of one kind
 * can never be offered as the other.
 *
 * [ttl] bounds how long a cursor may be resumed from. It is a hygiene bound, not a correctness one:
 * a walk's staleness is decided by the ledger, not by the clock.
 */
@ConfigurationProperties(prefix = "finaxis.accounting.ledger-cursor")
@Validated
data class LedgerCursorProperties(
    @field:NotBlank
    @field:Pattern(
        regexp = "^(?!\\$\\{).+$",
        message = "must resolve from configuration rather than an unresolved placeholder",
    )
    @field:Size(min = MINIMUM_SECRET_LENGTH)
    val secret: String,
    val ttl: Duration = DEFAULT_TTL,
) {
    init {
        require(!ttl.isZero && !ttl.isNegative) {
            "finaxis.accounting.ledger-cursor.ttl must be positive"
        }
    }

    /** The shortest secret accepted, and the shipped lifetime. */
    companion object {
        /** Thirty-two characters: a full HMAC-SHA256 block of key material. */
        const val MINIMUM_SECRET_LENGTH: Int = 32

        /**
         * Half an hour: longer than a person reads a page, short enough to leave no standing link.
         */
        val DEFAULT_TTL: Duration = Duration.ofMinutes(30)
    }
}
