package com.finaxis.platform.lifecycle.adapter.outbound.keycloak

import com.finaxis.platform.common.integration.ExternalIntegration
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningException
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningGateway
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserProvisioningRequest
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserRef
import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.micrometer.core.instrument.MeterRegistry
import org.keycloak.admin.client.CreatedResponseUtil
import org.keycloak.admin.client.Keycloak
import org.keycloak.admin.client.resource.UsersResource
import org.keycloak.representations.idm.UserRepresentation
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import org.springframework.stereotype.Component

/**
 * Keycloak Admin REST implementation of identity provisioning. Every call goes through one
 * [ExternalIntegration], makes one attempt, and fails as an [IdentityProvisioningException] whose
 * kind comes from [KeycloakFailures].
 */
@Component
@ConditionalOnProperty("finaxis.keycloak.admin.enabled", havingValue = "true")
class KeycloakAdminGateway(
    private val keycloak: Keycloak,
    private val properties: KeycloakAdminProperties,
    circuitBreakerFactory: CircuitBreakerFactory<*, *>,
    bulkheads: BulkheadRegistry,
    meterRegistry: MeterRegistry,
) : IdentityProvisioningGateway {
    private val integration =
        ExternalIntegration(
            INTEGRATION,
            circuitBreakerFactory,
            bulkheads.bulkhead(INTEGRATION),
            meterRegistry,
        ) {
            KeycloakFailures.classify(it, "call Keycloak")
        }

    override fun findOrCreateUser(request: KeycloakUserProvisioningRequest): KeycloakUserRef {
        findUser(request)?.let { return KeycloakUserRef(it, created = false) }
        return try {
            KeycloakUserRef(createUser(request), created = true)
        } catch (ex: IdentityProvisioningException) {
            KeycloakUserRef(findAfterFailedCreate(request, ex), created = false)
        }
    }

    /**
     * Looks again when the create may have happened. A conflict with a user that cannot then be
     * found will not go away by itself, so it is rejected.
     */
    private fun findAfterFailedCreate(
        request: KeycloakUserProvisioningRequest,
        failure: IdentityProvisioningException,
    ): String =
        when (failure.kind) {
            IntegrationFailureKind.OUTCOME_UNKNOWN -> {
                findUser(request) ?: throw failure
            }

            IntegrationFailureKind.CONFLICT -> {
                findUser(request) ?: throw rejected("Keycloak reports a conflict with no user.")
            }

            else -> {
                throw failure
            }
        }

    /**
     * Sends the invitation email: the configured required actions (verify email, set a password),
     * with a link that lives for the configured lifespan and, when a redirect is configured, lands
     * the user there afterwards.
     */
    override fun sendRequiredActionsEmail(subject: String) {
        call("send required actions email", KeycloakCall.USER_WRITE) {
            val user = users().get(subject)
            val lifespan = properties.invitationLifespan.seconds.toInt()
            val redirectUri = properties.invitationRedirectUri?.takeIf(String::isNotBlank)
            val redirectClient =
                properties.invitationRedirectClientId?.takeIf(String::isNotBlank)
            if (redirectUri != null && redirectClient != null) {
                user.executeActionsEmail(
                    redirectClient,
                    redirectUri,
                    lifespan,
                    properties.invitationRequiredActions,
                )
            } else {
                user.executeActionsEmail(properties.invitationRequiredActions, lifespan)
            }
        }
    }

    private fun users(): UsersResource = keycloak.realm(properties.realm).users()

    /** The subject of the user with this email, or with this username and the same email. */
    private fun findUser(request: KeycloakUserProvisioningRequest): String? {
        val byEmail =
            call("search user by email", KeycloakCall.READ) {
                users().searchByEmail(request.email, true)
            }
        byEmail.firstOrNull()?.let { return it.id }
        val byUsername =
            call("search user by username", KeycloakCall.READ) {
                users().searchByUsername(request.username, true)
            }
        val user = byUsername.firstOrNull() ?: return null
        if (!request.email.equals(user.email, ignoreCase = true)) {
            throw rejected("The username belongs to a Keycloak user with another email.")
        }
        return user.id
    }

    private fun createUser(request: KeycloakUserProvisioningRequest): String =
        call("create user", KeycloakCall.REALM_WRITE) {
            users()
                .create(
                    UserRepresentation().apply {
                        email = request.email
                        username = request.username
                        firstName = request.displayName
                        isEnabled = true
                        isEmailVerified = false
                    },
                ).use(CreatedResponseUtil::getCreatedId)
        }

    private fun <T : Any> call(
        action: String,
        call: KeycloakCall,
        supplier: () -> T,
    ): T = integration.call({ KeycloakFailures.classify(it, action, call) }, supplier)

    private fun rejected(message: String) =
        IdentityProvisioningException(IntegrationFailureKind.REJECTED, message)

    private companion object {
        const val INTEGRATION = "keycloakAdmin"
    }
}
