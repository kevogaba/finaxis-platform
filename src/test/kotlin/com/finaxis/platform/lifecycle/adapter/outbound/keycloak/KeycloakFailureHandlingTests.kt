package com.finaxis.platform.lifecycle.adapter.outbound.keycloak

import com.finaxis.platform.common.integration.ImmediateCircuitBreakers
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.lifecycle.application.port.outbound.IdentityProvisioningException
import com.finaxis.platform.lifecycle.application.port.outbound.KeycloakUserProvisioningRequest
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The real Keycloak admin client against a local HTTP server that misbehaves on purpose: what each
 * failure becomes, and that a create whose answer was lost never makes a second user.
 */
class KeycloakFailureHandlingTests {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = this@KeycloakFailureHandlingTests.executor
            createContext("/") { exchange -> exchange.use(::answer) }
            start()
        }
    private var token: (HttpExchange) -> Unit = { it.json(200, TOKEN) }
    private var search: (HttpExchange) -> Unit = { it.json(200, "[]") }
    private var create: (HttpExchange) -> Unit = { it.created() }
    private var creates = 0

    @AfterEach
    fun stop() {
        server.stop(0)
        executor.close()
    }

    @ParameterizedTest
    @CsvSource(
        "400,,REJECTED",
        "401,,MISCONFIGURED",
        "403,,MISCONFIGURED",
        "404,,MISCONFIGURED",
        "429,,RATE_LIMITED",
        "429,120,RATE_LIMITED",
        "500,,UNAVAILABLE",
        "502,,UNAVAILABLE",
        "503,,UNAVAILABLE",
        "503,120,RATE_LIMITED",
    )
    fun `a refused search has the kind of its status`(
        status: Int,
        retryAfter: Long?,
        kind: IntegrationFailureKind,
    ) {
        search = { exchange ->
            retryAfter?.let { exchange.responseHeaders.add("Retry-After", it.toString()) }
            exchange.json(status, """{"error":"member@example.test"}""")
        }

        val failure = assertFailsWith<IdentityProvisioningException> { provision() }

        assertEquals(kind, failure.kind)
        assertEquals(retryAfter?.let(Duration::ofSeconds), failure.retryAfter)
        assertFalse(failure.message.orEmpty().contains("example.test"))
        assertEquals(0, creates)
    }

    @Test
    fun `a refused login is a configuration problem`() {
        token = { it.json(401, """{"error":"invalid_client"}""") }

        val failure = assertFailsWith<IdentityProvisioningException> { provision() }

        assertEquals(IntegrationFailureKind.MISCONFIGURED, failure.kind)
    }

    @Test
    fun `a server that is down is unavailable`() {
        server.stop(0)

        val failure = assertFailsWith<IdentityProvisioningException> { provision() }

        assertEquals(IntegrationFailureKind.UNAVAILABLE, failure.kind)
    }

    @Test
    fun `a slow search times out as unavailable`() {
        search = { Thread.sleep(SLOW_MILLIS) }

        val failure = assertFailsWith<IdentityProvisioningException> { provision() }

        assertEquals(IntegrationFailureKind.UNAVAILABLE, failure.kind)
    }

    @Test
    fun `a create whose answer is lost finds the user it made`() {
        create = {
            search = { found -> found.json(200, "[$MEMBER]") }
            Thread.sleep(SLOW_MILLIS)
        }

        val user = provision()

        assertEquals("subject-1", user.subject)
        assertEquals(1, creates)
    }

    @Test
    fun `a create whose answer is lost and left no user is reported as unknown`() {
        create = { Thread.sleep(SLOW_MILLIS) }

        val failure = assertFailsWith<IdentityProvisioningException> { provision() }

        assertEquals(IntegrationFailureKind.OUTCOME_UNKNOWN, failure.kind)
        assertEquals(1, creates)
    }

    @Test
    fun `a conflict is resolved by finding the user someone else just made`() {
        create = {
            search = { found -> found.json(200, "[$MEMBER]") }
            it.json(409, "{}")
        }

        assertEquals("subject-1", provision().subject)
    }

    @Test
    fun `a conflict with a user that cannot be found needs a person`() {
        create = { it.json(409, "{}") }

        val failure = assertFailsWith<IdentityProvisioningException> { provision() }

        assertEquals(IntegrationFailureKind.REJECTED, failure.kind)
    }

    @Test
    fun `a username that belongs to another email is refused and nothing is created`() {
        search = { exchange ->
            val byUsername = exchange.requestURI.query.contains("username=")
            exchange.json(200, if (byUsername) "[$STRANGER]" else "[]")
        }

        val failure = assertFailsWith<IdentityProvisioningException> { provision() }

        assertEquals(IntegrationFailureKind.REJECTED, failure.kind)
        assertEquals(0, creates)
    }

    @Test
    fun `a new user is created once with the identifier Keycloak gave it`() {
        val user = provision()

        assertEquals("subject-2", user.subject)
        assertTrue(user.created)
        assertEquals(1, creates)
    }

    private fun provision() =
        gateway().findOrCreateUser(
            KeycloakUserProvisioningRequest(EMAIL, "member", "Member One"),
        )

    private fun gateway(): KeycloakAdminGateway {
        val properties =
            KeycloakAdminProperties(
                serverUrl = "http://localhost:${server.address.port}",
                realm = "finaxis",
                clientId = "finaxis-platform-admin",
                clientSecret = "not-a-secret",
                enabled = true,
                readTimeoutMillis = READ_TIMEOUT_MILLIS,
            )
        return KeycloakAdminGateway(
            KeycloakAdminConfiguration().keycloakAdminClient(properties),
            properties,
            ImmediateCircuitBreakers(),
            BulkheadRegistry.ofDefaults(),
            SimpleMeterRegistry(),
        )
    }

    private fun answer(exchange: HttpExchange) {
        exchange.requestBody.readAllBytes()
        when {
            exchange.requestURI.path.endsWith("/token") -> {
                token(exchange)
            }

            exchange.requestMethod == "POST" -> {
                creates++
                create(exchange)
            }

            else -> {
                search(exchange)
            }
        }
    }

    private fun HttpExchange.json(
        status: Int,
        body: String,
    ) {
        responseHeaders.add("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }

    private fun HttpExchange.created() {
        responseHeaders.add("Location", "http://localhost/admin/realms/finaxis/users/subject-2")
        sendResponseHeaders(201, -1)
    }

    private companion object {
        const val EMAIL = "member@example.test"
        const val READ_TIMEOUT_MILLIS = 500L
        const val SLOW_MILLIS = 1_500L
        const val TOKEN = """{"access_token":"t","expires_in":300,"token_type":"Bearer"}"""
        const val MEMBER = """{"id":"subject-1","username":"member","email":"$EMAIL"}"""
        const val STRANGER =
            """{"id":"subject-9","username":"member","email":"other@example.test"}"""
    }
}
