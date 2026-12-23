package com.finaxis.platform.iam.adapter.inbound.security

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Spring Security's own decoder against a real HTTP key endpoint that fails in the ways Keycloak
 * does: gone, answering an error, and answering too slowly.
 */
class LastKnownSigningKeysTests {
    private val key = RSAKeyGenerator(KEY_BITS).keyID("known").generate()
    private val clock = MovableClock()
    private var published = key
    private var status = OK
    private var delay = Duration.ZERO
    private var requests = 0
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/keys") { exchange ->
                requests++
                Thread.sleep(delay)
                val body = JWKSet(published.toPublicJWK()).toString().toByteArray()
                exchange.use {
                    it.sendResponseHeaders(status, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            start()
        }

    @AfterTest
    fun stopServer() = server.stop(0)

    @Test
    fun `a token is accepted while the key endpoint is gone, for the tolerated time`() {
        val decoder = decoder()
        decoder.decode(token(key))
        server.stop(0)

        clock.advance(Duration.ofMinutes(59))
        assertEquals("someone", decoder.decode(token(key)).subject)

        clock.advance(Duration.ofMinutes(2))
        val failure = assertFailsWith<JwtException> { decoder.decode(token(key)) }
        assertFalse(failure is BadJwtException, "an unchecked token is not an invalid one")
    }

    @Test
    fun `a tolerated time shorter than the check interval is kept to`() {
        val decoder = decoder(SigningKeyProperties(outageTolerance = Duration.ofMinutes(1)))
        decoder.decode(token(key))
        server.stop(0)

        clock.advance(Duration.ofSeconds(59))
        assertEquals("someone", decoder.decode(token(key)).subject)

        clock.advance(Duration.ofSeconds(1))
        assertFailsWith<JwtException> { decoder.decode(token(key)) }
    }

    @Test
    fun `with no tolerated time the keys are asked for each time`() {
        val decoder = decoder(SigningKeyProperties(outageTolerance = Duration.ZERO))
        repeat(2) { assertEquals("someone", decoder.decode(token(key)).subject) }
        assertEquals(2, requests)
        server.stop(0)

        assertFailsWith<JwtException> { decoder.decode(token(key)) }
    }

    @Test
    fun `an error answer is tolerated like no answer`() {
        val decoder = decoder()
        decoder.decode(token(key))
        status = UNAVAILABLE
        clock.advance(CHECK_INTERVAL)

        assertEquals("someone", decoder.decode(token(key)).subject)
        assertEquals(2, requests)
    }

    @Test
    fun `keys just received are not asked for again`() {
        val decoder = decoder()

        repeat(3) { decoder.decode(token(key)) }

        assertEquals(1, requests)
    }

    @Test
    fun `an unknown key is asked for at once, so a new key works before the next check`() {
        val decoder = decoder()
        decoder.decode(token(key))
        val rotated = RSAKeyGenerator(KEY_BITS).keyID("rotated").generate()
        published = rotated

        assertEquals("someone", decoder.decode(token(rotated)).subject)
    }

    @Test
    fun `tokens that name unknown keys cannot make every request wait during an outage`() {
        val decoder = decoder()
        decoder.decode(token(key))
        status = UNAVAILABLE
        val unknown = RSAKeyGenerator(KEY_BITS).keyID("unknown").generate()

        repeat(5) { assertFailsWith<BadJwtException> { decoder.decode(token(unknown)) } }
        assertEquals(2, requests, "one attempt, then a pause")

        status = OK
        clock.advance(Duration.ofSeconds(11))
        decoder.decode(token(key))
        assertEquals(3, requests)
    }

    @Test
    fun `a slow answer is given up at the timeout`() {
        val decoder = decoder(SigningKeyProperties(timeout = Duration.ofMillis(200)))
        decoder.decode(token(key))
        delay = Duration.ofSeconds(3)
        clock.advance(CHECK_INTERVAL)

        val started = System.nanoTime()
        decoder.decode(token(key))

        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2))
    }

    @Test
    fun `no key was ever received, so nothing is accepted`() {
        status = UNAVAILABLE

        val failure = assertFailsWith<JwtException> { decoder().decode(token(key)) }

        assertFalse(failure is BadJwtException)
    }

    @Test
    fun `an answer renews the tolerated time`() {
        val decoder = decoder()
        decoder.decode(token(key))
        clock.advance(Duration.ofMinutes(50))
        decoder.decode(token(key))
        status = UNAVAILABLE
        clock.advance(Duration.ofMinutes(50))

        assertEquals("someone", decoder.decode(token(key)).subject)
    }

    @Test
    fun `a token signed by another key is still refused during an outage`() {
        val decoder = decoder()
        decoder.decode(token(key))
        server.stop(0)
        val other = RSAKeyGenerator(KEY_BITS).keyID("known").generate()

        assertFailsWith<BadJwtException> { decoder.decode(token(other)) }
    }

    private fun decoder(properties: SigningKeyProperties = SigningKeyProperties()) =
        NimbusJwtDecoder
            .withJwkSetUri("http://127.0.0.1:${server.address.port}/keys")
            .also { SigningKeyConfiguration().signingKeyCache(properties, clock).customize(it) }
            .build()

    private fun token(signingKey: RSAKey): String =
        SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.keyID).build(),
            JWTClaimsSet.Builder().subject("someone").build(),
        ).apply { sign(RSASSASigner(signingKey)) }.serialize()

    private class MovableClock : Clock() {
        private var now = Instant.parse("2026-12-23T08:00:00Z")

        fun advance(by: Duration) {
            now = now.plus(by)
        }

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private companion object {
        const val KEY_BITS = 2048
        const val OK = 200
        const val UNAVAILABLE = 503
        val CHECK_INTERVAL: Duration = Duration.ofMinutes(5)
    }
}
