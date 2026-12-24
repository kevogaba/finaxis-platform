package com.finaxis.platform.lifecycle.adapter.outbound.keycloak

import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningException
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningGateway
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserProvisioningRequest
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserRef
import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.micrometer.core.instrument.MeterRegistry
import jakarta.ws.rs.client.ClientBuilder
import org.keycloak.OAuth2Constants
import org.keycloak.admin.client.Keycloak
import org.keycloak.admin.client.KeycloakBuilder
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Type-safe Keycloak admin-client configuration. */
@ConfigurationProperties("finaxis.keycloak.admin")
data class KeycloakAdminProperties(
    val serverUrl: String,
    val realm: String,
    val clientId: String,
    val clientSecret: String,
    val enabled: Boolean = false,
    val connectTimeoutMillis: Long = 3_000,
    val readTimeoutMillis: Long = 10_000,
    /**
     * The required actions the invitation email asks the user to complete. A user is created with
     * no credentials, so `UPDATE_PASSWORD` is what lets them sign in at all.
     */
    val invitationRequiredActions: List<String> = listOf("VERIFY_EMAIL", "UPDATE_PASSWORD"),
    /** How long the emailed link stays valid; Keycloak's own default is 12 hours. */
    val invitationLifespan: Duration = Duration.ofHours(INVITATION_LIFESPAN_HOURS),
    /** Where the user lands after the actions, with [invitationRedirectClientId]; none unset. */
    val invitationRedirectUri: String? = null,
    /** The Keycloak client that owns [invitationRedirectUri], which must allow it. */
    val invitationRedirectClientId: String? = null,
) {
    init {
        require(!enabled || clientSecret.isNotBlank()) {
            "finaxis.keycloak.admin.client-secret is required while " +
                "finaxis.keycloak.admin.enabled is true"
        }
    }

    private companion object {
        const val INVITATION_LIFESPAN_HOURS = 72L
    }
}

/**
 * Registers the identity gateway, chosen inside [identityProvisioningGateway] from
 * `finaxis.keycloak.admin.enabled` as it is when the application starts. Not
 * `@ConditionalOnProperty`: Spring AOT freezes that at image build, so a container could not turn
 * provisioning on (see `docs/operations/native-image-deployment.md`).
 */
@Configuration
@EnableConfigurationProperties(KeycloakAdminProperties::class)
class KeycloakAdminConfiguration {
    /**
     * Builds the Keycloak admin client, which connects on its first call. Lazy, so that it is
     * created only when [identityProvisioningGateway] asks for it.
     */
    @Bean
    @Lazy
    fun keycloakAdminClient(properties: KeycloakAdminProperties): Keycloak {
        val client =
            ClientBuilder
                .newBuilder()
                .connectTimeout(properties.connectTimeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(properties.readTimeoutMillis, TimeUnit.MILLISECONDS)
                .build()
        return KeycloakBuilder
            .builder()
            .serverUrl(properties.serverUrl)
            .realm(properties.realm)
            .grantType(OAuth2Constants.CLIENT_CREDENTIALS)
            .clientId(properties.clientId)
            .clientSecret(properties.clientSecret)
            .resteasyClient(client)
            .build()
    }

    /** The Keycloak gateway while provisioning is enabled, otherwise one that refuses each call. */
    @Bean
    fun identityProvisioningGateway(
        properties: KeycloakAdminProperties,
        keycloak: ObjectProvider<Keycloak>,
        circuitBreakerFactory: CircuitBreakerFactory<*, *>,
        bulkheads: BulkheadRegistry,
        meterRegistry: MeterRegistry,
    ): IdentityProvisioningGateway =
        if (properties.enabled) {
            KeycloakAdminGateway(
                keycloak.getObject(),
                properties,
                circuitBreakerFactory,
                bulkheads,
                meterRegistry,
            )
        } else {
            DisabledIdentityProvisioningGateway()
        }
}

private class DisabledIdentityProvisioningGateway : IdentityProvisioningGateway {
    override fun findOrCreateUser(request: KeycloakUserProvisioningRequest): KeycloakUserRef =
        throw disabled()

    override fun sendRequiredActionsEmail(subject: String): Unit = throw disabled()

    private fun disabled() =
        IdentityProvisioningException(IntegrationFailureKind.MISCONFIGURED, DISABLED_MESSAGE)

    private companion object {
        const val DISABLED_MESSAGE = "Keycloak admin provisioning is disabled."
    }
}
