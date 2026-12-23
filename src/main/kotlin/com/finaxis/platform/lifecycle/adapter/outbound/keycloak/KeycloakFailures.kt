package com.finaxis.platform.lifecycle.adapter.outbound.keycloak

import com.finaxis.platform.common.integration.IntegrationBusyException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import java.net.ConnectException
import java.net.UnknownHostException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLHandshakeException

/** What a Keycloak call does, which decides what a lost answer or a missing resource means. */
internal enum class KeycloakCall(
    val writes: Boolean,
) {
    /** Reads the realm: repeating it is always safe. */
    READ(writes = false),

    /** Writes to the realm, which must exist. */
    REALM_WRITE(writes = true),

    /** Acts on one user, who may have been deleted in Keycloak. */
    USER_WRITE(writes = true),
}

/** Turns a failed Keycloak call into one of the six failure kinds, by status and type only. */
internal object KeycloakFailures {
    private const val TOO_MANY_REQUESTS = 429
    private val CLIENT_ERRORS = 400..499

    /** Classifies [failure] of a [call] that was trying to [action]. */
    fun classify(
        failure: Throwable,
        action: String,
        call: KeycloakCall = KeycloakCall.READ,
    ): IdentityProvisioningException {
        // The admin client asks for its token inside the call, so a refused login arrives wrapped.
        val response =
            failure.chain().firstNotNullOfOrNull { (it as? WebApplicationException)?.response }
        val retryAfter = response?.retryAfter()
        return IdentityProvisioningException(
            kind =
                if (response == null) {
                    failure.connectionKind(call)
                } else {
                    kindOf(response.status, retryAfter, call)
                },
            message = "Keycloak admin failed to $action.",
            cause = failure,
            retryAfter = retryAfter,
        )
    }

    private fun kindOf(
        status: Int,
        retryAfter: Duration?,
        call: KeycloakCall,
    ): IntegrationFailureKind =
        when (status) {
            TOO_MANY_REQUESTS -> {
                IntegrationFailureKind.RATE_LIMITED
            }

            Response.Status.SERVICE_UNAVAILABLE.statusCode -> {
                if (retryAfter == null) {
                    IntegrationFailureKind.UNAVAILABLE
                } else {
                    IntegrationFailureKind.RATE_LIMITED
                }
            }

            Response.Status.UNAUTHORIZED.statusCode, Response.Status.FORBIDDEN.statusCode -> {
                IntegrationFailureKind.MISCONFIGURED
            }

            Response.Status.NOT_FOUND.statusCode -> {
                // Without a user in the path, it is the realm or the server URL that is wrong.
                if (call == KeycloakCall.USER_WRITE) {
                    IntegrationFailureKind.REJECTED
                } else {
                    IntegrationFailureKind.MISCONFIGURED
                }
            }

            Response.Status.CONFLICT.statusCode -> {
                IntegrationFailureKind.CONFLICT
            }

            else -> {
                if (status in CLIENT_ERRORS) {
                    IntegrationFailureKind.REJECTED
                } else {
                    IntegrationFailureKind.UNAVAILABLE
                }
            }
        }

    /** No answer: unknown only when a write may have reached Keycloak. */
    private fun Throwable.connectionKind(call: KeycloakCall): IntegrationFailureKind =
        if (call.writes && chain().none { it.isNeverSent() }) {
            IntegrationFailureKind.OUTCOME_UNKNOWN
        } else {
            IntegrationFailureKind.UNAVAILABLE
        }

    private fun Throwable.isNeverSent(): Boolean =
        this is ConnectException ||
            this is UnknownHostException ||
            this is SSLHandshakeException ||
            this is CallNotPermittedException ||
            this is IntegrationBusyException

    private fun Response.retryAfter(): Duration? {
        val header = getHeaderString(HttpHeaders.RETRY_AFTER)?.trim() ?: return null
        val wait =
            header.toLongOrNull()?.let(Duration::ofSeconds)
                ?: runCatching {
                    Duration.between(
                        Instant.now(),
                        ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME),
                    )
                }.getOrNull()
        return wait?.takeUnless(Duration::isNegative)
    }

    private fun Throwable.chain(): Sequence<Throwable> =
        generateSequence(this) { it.cause }.take(MAX_CAUSES)

    private const val MAX_CAUSES = 20
}
