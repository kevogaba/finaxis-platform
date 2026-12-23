package com.finaxis.platform.lifecycle.application.port.outbound

import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import java.time.Duration

/**
 * Outbound identity-provider provisioning port owned by lifecycle application workflows.
 */
interface IdentityProvisioningGateway {
    /**
     * Finds an existing Keycloak user by email and username before creating a new user.
     *
     * Implementations must never create a duplicate identity for the same email or username. A
     * create whose outcome is unknown, or that the provider reports as a conflict, is followed by
     * another lookup. A user that has the username but another email is somebody else, and is
     * refused as `REJECTED`.
     */
    fun findOrCreateUser(request: KeycloakUserProvisioningRequest): KeycloakUserRef

    /** Sends Keycloak required-action email for the provisioned subject. */
    fun sendRequiredActionsEmail(subject: String)
}

/** Request needed to provision a Keycloak user without handling any password material. */
data class KeycloakUserProvisioningRequest(
    val email: String,
    val username: String,
    val displayName: String,
)

/** Reference to an existing or newly-created Keycloak user. */
data class KeycloakUserRef(
    val subject: String,
    val created: Boolean,
)

/** A failed call to the identity provider, or an identity it holds that is not this user's. */
class IdentityProvisioningException(
    kind: IntegrationFailureKind,
    message: String,
    cause: Throwable? = null,
    retryAfter: Duration? = null,
) : IntegrationException(kind, message, cause, retryAfter)
