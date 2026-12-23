package com.finaxis.platform.common.documents

import com.finaxis.platform.common.documents.adapter.outbound.s3.S3ObjectStorageConfiguration
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/** The S3 adapter against answers a real store gives only when something is wrong (#535). */
class S3ObjectStorageTests {
    @Test
    fun `deleting a missing object succeeds`() {
        answering({ it.error(404, "NoSuchKey") }) { storage -> storage.delete("key") }
    }

    @Test
    fun `deleting from a missing bucket fails`() {
        answering({ it.error(404, "NoSuchBucket") }) { storage ->
            assertThatThrownBy { storage.delete("key") }
                .isInstanceOf(ObjectStorageException::class.java)
        }
    }

    @Test
    fun `a failing store is called once`() {
        val calls = AtomicInteger()
        answering({
            calls.incrementAndGet()
            it.error(500, "InternalError")
        }) { storage ->
            assertThatThrownBy { storage.delete("key") }
                .isInstanceOf(ObjectStorageException::class.java)
        }
        assertThat(calls).hasValue(1)
    }

    @Test
    fun `a missing object reads as absent and a long one is cut at the limit`() {
        answering({ it.error(404, "NoSuchKey") }) { storage ->
            assertThat(storage.get("key", 10)).isNull()
        }
        answering({ exchange ->
            exchange.sendResponseHeaders(200, 100)
            exchange.responseBody.write(ByteArray(100))
        }) { storage -> assertThat(storage.get("key", 10)).hasSize(10) }
    }

    @Test
    fun `a body that trickles is cut off by the call timeout`() {
        assertCutOff { exchange ->
            repeat(TRICKLED_BYTES) {
                exchange.responseBody.write(0)
                exchange.responseBody.flush()
                Thread.sleep(100)
            }
        }
    }

    @Test
    fun `a body that stalls is cut off by the call timeout`() {
        assertCutOff { exchange ->
            exchange.responseBody.write(0)
            exchange.responseBody.flush()
            Thread.sleep(STALL_MILLIS)
        }
    }

    /** A 200 whose body [send] never finishes in time: the call fails long before the body ends. */
    private fun assertCutOff(send: (HttpExchange) -> Unit) {
        answering({ exchange ->
            exchange.sendResponseHeaders(200, TRICKLED_BYTES.toLong())
            send(exchange)
        }) { storage ->
            val started = System.nanoTime()

            assertThatThrownBy { storage.get("key", TRICKLED_BYTES + 1) }
                .isInstanceOf(ObjectStorageException::class.java)

            assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isLessThan(Duration.ofSeconds(5))
            assertThat(Thread.currentThread().isInterrupted).isFalse()
        }
    }

    private fun HttpExchange.error(
        status: Int,
        code: String,
    ) {
        val body = "<Error><Code>$code</Code><Message>m</Message></Error>".toByteArray()
        responseHeaders.add("Content-Type", "application/xml")
        sendResponseHeaders(status, body.size.toLong())
        responseBody.write(body)
    }

    private fun answering(
        answer: (HttpExchange) -> Unit,
        test: (ObjectStorage) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            // The client hanging up mid-body is part of what is tested.
            try {
                exchange.use(answer)
            } catch (_: IOException) {
                // Expected when the client hangs up.
            }
        }
        server.start()
        val properties =
            DocumentProperties(
                "http://127.0.0.1:${server.address.port}",
                "us-east-1",
                "bucket",
                "access",
                "secret",
                apiCallAttemptTimeout = Duration.ofSeconds(1),
                apiCallTimeout = Duration.ofSeconds(1),
            )
        val configuration = S3ObjectStorageConfiguration()
        try {
            configuration.documentS3Client(properties).use { client ->
                test(configuration.objectStorage(client, properties))
            }
        } finally {
            server.stop(0)
        }
    }

    private companion object {
        /** At one byte each 100 ms, 20 s of body: far past the 1 s call timeout. */
        const val TRICKLED_BYTES = 200

        /** Past the 5 s the test allows, under the client's 10 s socket timeout. */
        const val STALL_MILLIS = 8_000L
    }
}
