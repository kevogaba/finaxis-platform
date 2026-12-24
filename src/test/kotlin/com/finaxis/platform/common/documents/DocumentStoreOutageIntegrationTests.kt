package com.finaxis.platform.common.documents

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.common.documents.adapter.outbound.s3.S3ObjectStorageConfiguration
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.integration.withConfiguredCircuitBreakers
import com.finaxis.platform.ignoringFailure
import io.github.resilience4j.bulkhead.BulkheadFullException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * The document store's adapter, with the circuit breaker and time limit `application.yaml`
 * configures, against SeaweedFS behind a relay that can go down or stop answering.
 */
class DocumentStoreOutageIntegrationTests {
    private val relay =
        InterruptibleRelay(
            SharedTestContainers.seaweedfs.host,
            SharedTestContainers.s3Endpoint.substringAfterLast(':').toInt(),
        )
    private val key = "outage/${UUID.randomUUID()}"

    @AfterEach
    fun closeRelay() = relay.close()

    @Test
    fun `an outage opens the circuit, and the store is used again when it returns`() {
        withStorage(overrides = arrayOf("$CIRCUIT.wait-duration-in-open-state=300ms")) { storage ->
            storage.put(key, CONTENT)
            relay.state = InterruptibleRelay.State.DOWN
            repeat(20) { assertKind(IntegrationFailureKind.UNAVAILABLE) { storage.get(key, 10) } }
            val reached = relay.connections
            assertKind(IntegrationFailureKind.UNAVAILABLE) { storage.put(key, CONTENT) }
            assertThat(relay.connections).describedAs("an open circuit").isEqualTo(reached)

            relay.state = InterruptibleRelay.State.UP

            await().atMost(Duration.ofSeconds(10)).ignoreExceptions().untilAsserted {
                assertThat(storage.get(key, 10)).isEqualTo(CONTENT)
            }
            storage.delete(key)
            assertThat(storage.get(key, 10)).isNull()
        }
    }

    @Test
    fun `a store that stops answering is given up on`() {
        withStorage(timeout = Duration.ofSeconds(1)) { storage ->
            relay.state = InterruptibleRelay.State.SILENT
            val started = System.nanoTime()

            assertKind(IntegrationFailureKind.UNAVAILABLE) { storage.get(key, 10) }

            assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isLessThan(Duration.ofSeconds(5))
        }
    }

    @Test
    fun `refused credentials are reported as such and never open the circuit`() {
        withStorage(secretKey = "not-the-secret") { storage ->
            repeat(20) { assertKind(IntegrationFailureKind.MISCONFIGURED) { storage.get(key, 10) } }
        }
    }

    @Test
    fun `slow downloads are limited and take no place from uploads`() {
        withStorage(
            timeout = Duration.ofSeconds(6),
            overrides = arrayOf("$DOWNLOADS=1"),
        ) { storage ->
            relay.state = InterruptibleRelay.State.SILENT
            val slow = CompletableFuture.runAsync { ignoringFailure { storage.get(key, 10) } }
            await().until { relay.connections == 1 }

            val refused = assertKind(IntegrationFailureKind.UNAVAILABLE) { storage.get(key, 10) }

            assertThat(refused.message).isEqualTo(BulkheadFullException::class.java.name)
            assertThat(relay.connections).isEqualTo(1)
            relay.state = InterruptibleRelay.State.UP
            storage.put(key, CONTENT)
            slow.join()
        }
    }

    private fun assertKind(
        kind: IntegrationFailureKind,
        call: () -> Unit,
    ): ObjectStorageException {
        val failure = assertThrows<ObjectStorageException> { call() }
        assertThat(failure.kind).isEqualTo(kind)
        assertThat(failure.message).matches("[A-Za-z0-9.$]+")
        return failure
    }

    private fun withStorage(
        timeout: Duration = Duration.ofSeconds(2),
        secretKey: String = SharedTestContainers.S3_SECRET_KEY,
        overrides: Array<String> = emptyArray(),
        test: (ObjectStorage) -> Unit,
    ) {
        val properties =
            DocumentProperties(
                "http://127.0.0.1:${relay.port}",
                "us-east-1",
                SharedTestContainers.S3_BUCKET,
                SharedTestContainers.S3_ACCESS_KEY,
                secretKey,
                apiCallAttemptTimeout = timeout,
                apiCallTimeout = timeout,
            )
        val configuration = S3ObjectStorageConfiguration()
        withConfiguredCircuitBreakers(*overrides) { breakers, bulkheads ->
            configuration.documentS3Client(properties).use { client ->
                test(
                    configuration.objectStorage(
                        client,
                        properties,
                        breakers,
                        bulkheads,
                        SimpleMeterRegistry(),
                    ),
                )
            }
        }
    }

    private companion object {
        const val CIRCUIT = "resilience4j.circuitbreaker.instances.documentStore"
        const val DOWNLOADS =
            "resilience4j.bulkhead.instances.documentDownload.max-concurrent-calls"
        val CONTENT = byteArrayOf(1, 2, 3)
    }
}
