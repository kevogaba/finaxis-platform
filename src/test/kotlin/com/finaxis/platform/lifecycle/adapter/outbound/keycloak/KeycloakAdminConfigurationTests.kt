package com.finaxis.platform.lifecycle.adapter.outbound.keycloak

import com.finaxis.platform.common.integration.ImmediateCircuitBreakers
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningException
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningGateway
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserProvisioningRequest
import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.keycloak.admin.client.Keycloak
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.getBean
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * `finaxis.keycloak.admin.enabled` is read by the bean method when the application starts, so the
 * same image provisions users or refuses to, as the running container says.
 */
class KeycloakAdminConfigurationTests {
    private val clients = mock<ObjectProvider<Keycloak>>()

    @Test
    fun `enabled properties build the gateway on the admin client`() {
        whenever(clients.getObject()).thenReturn(mock<Keycloak>())

        assertIs<KeycloakAdminGateway>(gateway(properties(enabled = true, clientSecret = "secret")))
    }

    @Test
    fun `disabled properties never create the admin client and every call is misconfigured`() {
        val gateway = gateway(properties(enabled = false, clientSecret = ""))

        val failures =
            listOf(
                assertFailsWith<IdentityProvisioningException> {
                    gateway.findOrCreateUser(
                        KeycloakUserProvisioningRequest("a@example.test", "a", "A"),
                    )
                },
                assertFailsWith<IdentityProvisioningException> {
                    gateway.sendRequiredActionsEmail("subject")
                },
            )

        failures.forEach { assertEquals(IntegrationFailureKind.MISCONFIGURED, it.kind) }
        verifyNoInteractions(clients)
    }

    @Test
    fun `enabled without a client secret is refused and names the property`() {
        for (blank in listOf("", "   ")) {
            val refusal =
                assertFailsWith<IllegalArgumentException> {
                    properties(enabled = true, clientSecret = blank)
                }

            assertContains(
                refusal.message.orEmpty(),
                "finaxis.keycloak.admin.client-secret",
            )
        }
    }

    @Test
    fun `the application refuses to start when the environment enables it without a secret`() {
        for (blank in listOf("", "   ")) {
            started("true", blank).run { context ->
                val causes = generateSequence(context.startupFailure) { it.cause }
                assertContains(
                    causes.joinToString { it.message.orEmpty() },
                    "finaxis.keycloak.admin.client-secret is required",
                )
            }
        }
    }

    @Test
    fun `the application starts when the environment gives a secret or leaves it off`() {
        started("true", "secret").run { context ->
            assertNull(context.startupFailure)
            assertIs<KeycloakAdminGateway>(context.getBean<IdentityProvisioningGateway>())
        }
        started("false", "").run { context -> assertNull(context.startupFailure) }
    }

    /** The configuration bound from `application.yaml` through the variables a container sets. */
    private fun started(
        enabled: String,
        clientSecret: String,
    ): ApplicationContextRunner =
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withPropertyValues(
                "FINAXIS_KEYCLOAK_ADMIN_ENABLED=$enabled",
                "FINAXIS_KEYCLOAK_ADMIN_CLIENT_SECRET=$clientSecret",
            ).withBean(ImmediateCircuitBreakers::class.java)
            .withBean(BulkheadRegistry::class.java, { BulkheadRegistry.ofDefaults() })
            .withBean(SimpleMeterRegistry::class.java)
            .withUserConfiguration(KeycloakAdminConfiguration::class.java)

    private fun gateway(properties: KeycloakAdminProperties): IdentityProvisioningGateway =
        KeycloakAdminConfiguration().identityProvisioningGateway(
            properties,
            clients,
            ImmediateCircuitBreakers(),
            BulkheadRegistry.ofDefaults(),
            SimpleMeterRegistry(),
        )

    private fun properties(
        enabled: Boolean,
        clientSecret: String,
    ) = KeycloakAdminProperties(
        serverUrl = "http://localhost:8080",
        realm = "finaxis",
        clientId = "finaxis-platform-admin",
        clientSecret = clientSecret,
        enabled = enabled,
    )
}
