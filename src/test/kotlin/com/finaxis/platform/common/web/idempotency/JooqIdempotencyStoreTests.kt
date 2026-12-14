package com.finaxis.platform.common.web.idempotency

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.ignoringFailure
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import org.jooq.DSLContext
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqIdempotencyStoreTests(
    private val dsl: DSLContext,
    private val store: IdempotencyStore,
    private val replayResponseFactory: SafeReplayResponseFactory,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    @BeforeEach
    fun clearRecords() {
        dsl.deleteFrom(API_IDEMPOTENCY_RECORD).execute()
    }

    @Test
    fun `first acquisition inserts an in-progress record`() {
        val command = acquireCommand()

        val acquired = inTransaction { store.acquire(command) }

        assertIs<IdempotencyAcquisition.Acquired>(acquired)
        assertEquals(1, dsl.fetchCount(API_IDEMPOTENCY_RECORD))
        assertEquals(
            IdempotencyStatus.IN_PROGRESS.name,
            dsl
                .select(API_IDEMPOTENCY_RECORD.STATUS)
                .from(API_IDEMPOTENCY_RECORD)
                .fetchOne(API_IDEMPOTENCY_RECORD.STATUS),
        )
    }

    @Test
    fun `concurrent acquisition returns in progress within the configured wait budget`() {
        val timeout = Duration.ofMillis(200)
        val command = acquireCommand(inProgressTimeout = timeout)
        val firstAcquired = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        Executors.newVirtualThreadPerTaskExecutor().use { executorService ->
            try {
                val first =
                    executorService.submit<IdempotencyAcquisition> {
                        inTransaction {
                            store.acquire(command).also {
                                firstAcquired.countDown()
                                assertTrue(releaseFirst.await(10, TimeUnit.SECONDS))
                            }
                        }
                    }
                assertTrue(firstAcquired.await(10, TimeUnit.SECONDS))
                val startedAt = System.nanoTime()
                val second =
                    executorService.submit<IdempotencyAcquisition> {
                        inTransaction { store.acquire(command) }
                    }

                val secondResult =
                    second.get(timeout.multipliedBy(3).toMillis(), TimeUnit.MILLISECONDS)
                val elapsed = Duration.ofNanos(System.nanoTime() - startedAt)

                assertIs<IdempotencyAcquisition.InProgress>(secondResult)
                assertTrue(elapsed <= timeout.multipliedBy(3))
                releaseFirst.countDown()
                assertIs<IdempotencyAcquisition.Acquired>(first.get(10, TimeUnit.SECONDS))
            } finally {
                releaseFirst.countDown()
            }
        }
        assertEquals(1, dsl.fetchCount(API_IDEMPOTENCY_RECORD))
    }

    @Test
    fun `completed acquisition replays the exact stored response`() {
        val command = acquireCommand()
        val liveResponse =
            IdempotencyResponse(
                status = 201,
                headers = mapOf("Location" to "/api/v1/widgets/42", "ETag" to "\"v1\""),
                body = """{"id":42,"state":"CREATED"}""",
            )
        val response = replayResponseFactory.fromLive(liveResponse)
        inTransaction {
            assertIs<IdempotencyAcquisition.Acquired>(store.acquire(command))
            store.complete(command.scope, command.key, response)
        }

        val replay = inTransaction { store.acquire(command.copy(now = command.now.plusSeconds(1))) }

        assertEquals(
            liveResponse,
            assertIs<IdempotencyAcquisition.Replay>(replay).response.toLive(),
        )
    }

    @Test
    fun `request hash mismatch conflicts instead of replaying`() {
        val command = acquireCommand()
        complete(command)

        val failure =
            expectConflict {
                inTransaction {
                    store.acquire(
                        command.copy(
                            fingerprint = command.fingerprint.copy(requestHash = "different-body"),
                        ),
                    )
                }
            }

        assertEquals("idempotency_key_reused", failure.code)
    }

    @Test
    fun `actor mismatch conflicts instead of replaying`() {
        val command = acquireCommand()
        complete(command)

        val failure =
            expectConflict {
                inTransaction {
                    store.acquire(
                        command.copy(
                            fingerprint = command.fingerprint.copy(actorFingerprint = "actor-b"),
                        ),
                    )
                }
            }

        assertEquals("idempotency_key_reused", failure.code)
    }

    @Test
    fun `rolled back acquisition leaves no durable record`() {
        val command = acquireCommand()

        ignoringFailure {
            inTransaction<Unit> {
                store.acquire(command)
                error("business mutation failed")
            }
        }

        assertEquals(0, dsl.fetchCount(API_IDEMPOTENCY_RECORD))
    }

    @Test
    fun `expired completed record can be acquired as a new request`() {
        val command = acquireCommand(expiresAt = NOW.plusSeconds(5))
        complete(command)
        val replacement =
            command.copy(
                fingerprint = command.fingerprint.copy(actorFingerprint = "actor-after-expiry"),
                now = NOW.plusSeconds(6),
                expiresAt = NOW.plusSeconds(66),
            )

        val result = inTransaction { store.acquire(replacement) }

        assertIs<IdempotencyAcquisition.Acquired>(result)
        assertEquals(
            "actor-after-expiry",
            dsl
                .select(API_IDEMPOTENCY_RECORD.ACTOR_FINGERPRINT)
                .from(API_IDEMPOTENCY_RECORD)
                .fetchOne(API_IDEMPOTENCY_RECORD.ACTOR_FINGERPRINT),
        )
    }

    @Test
    fun `cleanup removes expired completed records in bounded batches`() {
        complete(acquireCommand(key = uuidV7(), expiresAt = NOW.minusSeconds(2)))
        complete(acquireCommand(key = uuidV7(), expiresAt = NOW.minusSeconds(1)))
        inTransaction {
            store.acquire(acquireCommand(key = uuidV7(), expiresAt = NOW.minusSeconds(1)))
        }
        complete(acquireCommand(key = uuidV7(), expiresAt = NOW.plusSeconds(60)))

        assertEquals(1, inTransaction { store.deleteExpiredCompleted(NOW, 1) })
        assertEquals(1, inTransaction { store.deleteExpiredCompleted(NOW, 1) })
        assertEquals(0, inTransaction { store.deleteExpiredCompleted(NOW, 1) })
        assertEquals(2, dsl.fetchCount(API_IDEMPOTENCY_RECORD))
    }

    private fun complete(command: IdempotencyAcquireCommand) {
        inTransaction {
            assertIs<IdempotencyAcquisition.Acquired>(store.acquire(command))
            store.complete(
                command.scope,
                command.key,
                replayResponseFactory.fromLive(
                    IdempotencyResponse(200, emptyMap(), """{"ok":true}"""),
                ),
            )
        }
    }

    private fun acquireCommand(
        key: UUID = uuidV7(),
        expiresAt: Instant = NOW.plus(Duration.ofDays(1)),
        inProgressTimeout: Duration = Duration.ofMinutes(5),
    ): IdempotencyAcquireCommand =
        IdempotencyAcquireCommand(
            scope = IdempotencyScope(uuidV7()),
            key = key,
            fingerprint =
                IdempotencyRequestFingerprint(
                    actorFingerprint = "actor-a",
                    method = "POST",
                    normalizedPath = "/api/v1/widgets",
                    requestHash = "body-sha-256",
                ),
            now = NOW,
            expiresAt = expiresAt,
            inProgressTimeout = inProgressTimeout,
        )

    private fun expectConflict(block: () -> Unit): ConflictException =
        try {
            block()
            fail("Expected an idempotency key conflict")
        } catch (failure: ConflictException) {
            failure
        }

    private fun <T> inTransaction(block: () -> T): T =
        requireNotNull(transaction.execute { block() })

    private companion object {
        val NOW: Instant = Instant.parse("2026-07-18T12:00:00Z")
    }
}
