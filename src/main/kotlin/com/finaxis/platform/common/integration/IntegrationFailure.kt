package com.finaxis.platform.common.integration

import java.time.Duration

/**
 * What went wrong with a call to an external service, and so what happens next (ADR 0063,
 * decision 7). An adapter chooses the kind from the response or the exception's type, never from
 * its message. A failure no rule names is [UNAVAILABLE]: repeating is safe, dropping is not.
 */
enum class IntegrationFailureKind {
    /** The service was not reached or could not serve the call. Retried with backoff. */
    UNAVAILABLE,

    /** The service asked for fewer calls. Retried no sooner than it said. */
    RATE_LIMITED,

    /** A write was sent and its answer never came. The caller looks before it repeats. */
    OUTCOME_UNKNOWN,

    /** Credentials, permissions or settings are wrong. Retried, for once they are corrected. */
    MISCONFIGURED,

    /** The service already holds something in the way. The caller reads again and decides. */
    CONFLICT,

    /** The service will never accept this request. Not retried: a person must look. */
    REJECTED,
    ;

    /** Whether running the same work again can succeed without a person changing it. */
    val retryable: Boolean get() = this != REJECTED

    /** Whether the failure says the service itself is struggling, so calls should pause. */
    val opensCircuit: Boolean get() = this == UNAVAILABLE || this == OUTCOME_UNKNOWN
}

/**
 * A failed call to an external service. [retryAfter] is how long the service asked callers to
 * wait. The message and cause may hold what the service said, so neither is stored or logged.
 */
open class IntegrationException(
    val kind: IntegrationFailureKind,
    message: String,
    cause: Throwable? = null,
    val retryAfter: Duration? = null,
) : RuntimeException(message, cause)

/** The kind of any failure: its own when it has one, else [IntegrationFailureKind.UNAVAILABLE]. */
val Throwable.failureKind: IntegrationFailureKind
    get() = (this as? IntegrationException)?.kind ?: IntegrationFailureKind.UNAVAILABLE
