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
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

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
