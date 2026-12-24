package com.finaxis.platform.iam.adapter.inbound.security

import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.JwkSetUriJwtDecoderBuilderCustomizer
import org.springframework.cache.Cache
import org.springframework.cache.support.SimpleValueWrapper
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** How this service depends on Keycloak's signing keys (`finaxis.security.signing-keys`). */
@ConfigurationProperties("finaxis.security.signing-keys")
data class SigningKeyProperties(
    /** How long one request for the keys may take. Every request may wait for it. */
    val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    /** How long the last keys received are still accepted while Keycloak does not answer. */
    val outageTolerance: Duration = Duration.ofHours(1),
) {
    init {
        require(timeout.isPositive) { "finaxis.security.signing-keys.timeout must be positive." }
        require(!outageTolerance.isNegative) {
            "finaxis.security.signing-keys.outage-tolerance must not be negative."
        }
    }

    private companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 5L
    }
}

/**
 * Lets tokens already issued keep working while Keycloak is down (ADR 0063, decision 15).
 *
 * Spring Boot's decoder is kept; no `spring.security.oauth2.resourceserver.jwt.*` property sets
 * its timeout or tolerates an outage, and Spring Security's own cache has neither.
 */
@Configuration(proxyBeanMethods = false)
class SigningKeyConfiguration {
    /** Reads the keys through [LastKnownSigningKeys]. */
    @Bean
    fun signingKeyCache(
        properties: SigningKeyProperties,
        clock: Clock,
    ) = JwkSetUriJwtDecoderBuilderCustomizer { it.cache(LastKnownSigningKeys(properties, clock)) }
}

/**
 * The decoder's key cache. It asks Keycloak again every [CHECK_INTERVAL] (sooner when the
 * tolerated time is shorter), or at once when a token names a key it does not know, and gives up on
 * an answer at the timeout. When Keycloak does not give the keys, the last ones received are used
 * for at most the tolerated time. A key Keycloak revoked during that time is still accepted, which
 * is why it is bounded.
 *
 * The decoder holds a lock while it asks, so every request waits for the answer. After a failure
 * this therefore does not ask again for [PAUSE_AFTER_FAILURE], whatever keys the tokens name.
 */
internal class LastKnownSigningKeys(
    private val properties: SigningKeyProperties,
    private val clock: Clock,
) : Cache {
    private val known = ConcurrentHashMap<Any, KnownKeys>()

    override fun getName(): String = "signing-keys"

    override fun getNativeCache(): Any = known

    override fun get(key: Any): Cache.ValueWrapper? = usable(key)?.let { SimpleValueWrapper(it) }

    override fun <T : Any> get(
        key: Any,
        type: Class<T>?,
    ): T? = usable(key)?.let { type?.cast(it) }

    // Any failure, whatever its type, means Keycloak did not give the keys.
    @Suppress("TooGenericExceptionCaught")
    override fun <T : Any> get(
        key: Any,
        valueLoader: Callable<T>,
    ): T? {
        @Suppress("UNCHECKED_CAST") // Only this method and put store a value under the key.
        usable(key)?.let { return it as T }
        return try {
            fetch(valueLoader).also { put(key, it) }
        } catch (failure: Exception) {
            val last =
                lastKnown(key, failure)
                    ?: throw Cache.ValueRetrievalException(key, valueLoader, failure)
            @Suppress("UNCHECKED_CAST")
            last as T
        }
    }

    override fun put(
        key: Any,
        value: Any?,
    ) {
        if (value == null) return
        val now = clock.instant()
        // Keys are never trusted unchecked for longer than the tolerated time.
        val fresh = minOf(CHECK_INTERVAL, properties.outageTolerance)
        known[key] = KnownKeys(value, receivedAt = now, askAgainAt = now.plus(fresh))
    }

    override fun evict(key: Any) {
        known.computeIfPresent(key) { _, last -> last.askAgainSoon() }
    }

    /** The decoder met a key it does not know. The last keys are kept: Keycloak may be down. */
    override fun clear() = known.replaceAll { _, last -> last.askAgainSoon() }

    private fun usable(key: Any): Any? =
        known[key]?.takeIf { clock.instant() < it.askAgainAt }?.value

    private fun <T : Any> fetch(loader: Callable<T>): T {
        val request = FutureTask(loader)
        Thread.ofVirtual().name("signing-keys").start(request)
        return try {
            request.get(properties.timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } finally {
            request.cancel(true)
        }
    }

    private fun lastKnown(
        key: Any,
        failure: Exception,
    ): Any? {
        val last = known[key]?.takeIf { clock.instant() < it.toleratedUntil() }
        if (last == null) {
            logger.error(
                "Keycloak's signing keys are unavailable ({}): no token can be checked.",
                failure.javaClass.simpleName,
            )
            return null
        }
        logger.warn(
            "Keycloak's signing keys are unavailable ({}): using those received at {}.",
            failure.javaClass.simpleName,
            last.receivedAt,
        )
        val again = minOf(clock.instant().plus(PAUSE_AFTER_FAILURE), last.toleratedUntil())
        known[key] = last.copy(askAgainAt = again, notBefore = again)
        return last.value
    }

    private fun KnownKeys.toleratedUntil(): Instant = receivedAt.plus(properties.outageTolerance)

    private fun KnownKeys.askAgainSoon(): KnownKeys = copy(askAgainAt = notBefore)

    /** Keys as received; [notBefore] keeps the pause after a failure when a token asks sooner. */
    private data class KnownKeys(
        val value: Any,
        val receivedAt: Instant,
        val askAgainAt: Instant,
        val notBefore: Instant = Instant.MIN,
    )

    private companion object {
        private val logger = LoggerFactory.getLogger(LastKnownSigningKeys::class.java)

        /** What Spring Security's decoder uses without a cache of its own. */
        private val CHECK_INTERVAL = Duration.ofMinutes(5)
        private val PAUSE_AFTER_FAILURE = Duration.ofSeconds(10)
    }
}
