package com.finaxis.platform.common.web.idempotency

import com.finaxis.platform.common.application.ConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.util.UUID

/**
 * Executes a mutation and its completed idempotency record in one database transaction.
 *
 * Two entries, one body. [execute] opens that transaction itself, at the database default
 * isolation ([IdempotencyTransactionMode.DEFAULT]). [executeInBoundaryTransaction] joins one an
 * [IdempotencyTransactionBoundary] opened for [IdempotencyTransactionMode.SERIALIZABLE], so the
 * boundary - and its serialization-failure retry - sits *outside* acquisition, and a retried
 * attempt acquires the key afresh against a row its failed predecessor rolled back.
 */
@Service
class IdempotencyExecutor(
    private val store: IdempotencyStore,
    private val replayResponseFactory: SafeReplayResponseFactory,
    private val properties: IdempotencyProperties,
    private val clock: Clock,
) {
    /** Acquires [key], executes one successful mutation, or replays its safe response. */
    @Transactional
    fun execute(
        scope: IdempotencyScope,
        key: UUID,
        fingerprint: IdempotencyRequestFingerprint,
        operation: () -> IdempotencyResponse,
    ): IdempotencyResponse = acquireAndRun(scope, key, fingerprint, operation)

    /**
     * [execute], joining the `SERIALIZABLE` transaction an [IdempotencyTransactionBoundary] opened.
     *
     * `MANDATORY`: called with no transaction open it fails before acquiring anything. The joined
     * transaction's declared isolation is checked too, because Spring joins whatever it finds
     * without comparing isolation; a boundary that opened anything but `SERIALIZABLE` is a wiring
     * defect, refused before the key is touched. Under `SERIALIZABLE`, a concurrent request with
     * the same key that took its snapshot before the holder committed is cancelled by PostgreSQL
     * with `40001` when it inserts the key (not `23505`; measured), and the boundary's retry then
     * replays the completed record.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun executeInBoundaryTransaction(
        scope: IdempotencyScope,
        key: UUID,
        fingerprint: IdempotencyRequestFingerprint,
        operation: () -> IdempotencyResponse,
    ): IdempotencyResponse {
        check(
            TransactionSynchronizationManager.getCurrentTransactionIsolationLevel() ==
                TransactionDefinition.ISOLATION_SERIALIZABLE,
        ) {
            "An isolation-aware idempotent mutation must run in the SERIALIZABLE transaction " +
                "its IdempotencyTransactionBoundary opened."
        }
        return acquireAndRun(scope, key, fingerprint, operation)
    }

    private fun acquireAndRun(
        scope: IdempotencyScope,
        key: UUID,
        fingerprint: IdempotencyRequestFingerprint,
        operation: () -> IdempotencyResponse,
    ): IdempotencyResponse {
        val now = clock.instant()
        val acquisition =
            store.acquire(
                IdempotencyAcquireCommand(
                    scope = scope,
                    key = key,
                    fingerprint = fingerprint,
                    now = now,
                    expiresAt = now.plus(properties.retention),
                    inProgressTimeout = properties.inProgressTimeout,
                ),
            )
        return when (acquisition) {
            IdempotencyAcquisition.Acquired -> {
                val response = replayResponseFactory.fromLive(operation())
                store.complete(scope, key, response)
                response.toLive()
            }

            is IdempotencyAcquisition.Replay -> {
                acquisition.response.toLive().copy(replayed = true)
            }

            IdempotencyAcquisition.InProgress -> {
                throw ConflictException(
                    code = "IDEMPOTENCY_REQUEST_IN_PROGRESS",
                    safeDetail = "A request with this idempotency key is already in progress.",
                )
            }
        }
    }
}
