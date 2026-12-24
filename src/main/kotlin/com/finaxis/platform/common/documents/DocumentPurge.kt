package com.finaxis.platform.common.documents

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.scheduling.BoundedRotation
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.OffsetDateTime

/**
 * What one purge run did: [purged] rows deleted, [failed] rows that threw (each logged by ids and
 * class name only), and the class name of the first such failure.
 */
data class DocumentPurgeResult(
    val purged: Int,
    val failed: Int,
    val failureClass: String? = null,
)

/**
 * The work of the recurring document purge (#535, ADR 0062 P2): deletes the object of every
 * `PURGING` row, and of every `PENDING` row older than `purge.pending-age` (an upload that was
 * abandoned or rolled back), then marks the row `PURGED` with a destroyed key.
 *
 * Each row has its own transaction, inside its tenant's [TenantDataScope], locked `FOR UPDATE SKIP
 * LOCKED`. A failed delete rolls back and the row is taken again. A run takes one bounded window,
 * chosen by the hour ([BoundedRotation]) and taken in random order, so rows that keep failing hold
 * back no other for good. After [STORE_FAILURES_TO_STOP] rows in a row that the store could not
 * serve, the run ends and leaves the rest to the next one.
 */
@Service
class DocumentPurge(
    private val objects: StoredObjectPurgeStore,
    private val storage: ObjectStorage,
    private val cipher: TenantDataCipher,
    private val properties: DocumentProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /** Runs once over this hour's window. */
    @Suppress("TooGenericExceptionCaught")
    fun run(): DocumentPurgeResult {
        val now = clock.instant()
        val cutoff = OffsetDateTime.now(clock).minus(properties.purge.pendingAge)
        val limit = properties.purge.batchSize
        val total = objects.countPurgeable(cutoff)
        val offset = BoundedRotation.windowOffset(total, limit, now.epochSecond / SECONDS_PER_HOUR)
        var purged = 0
        var failed = 0
        var failureClass: String? = null
        var storeFailures = 0
        for (candidate in objects.purgeable(cutoff, limit, offset).shuffled()) {
            try {
                if (purge(candidate, cutoff)) purged++
                storeFailures = 0
            } catch (ex: RuntimeException) {
                storeFailures = if (ex.isStoreFailure()) storeFailures + 1 else 0
                failed++
                if (failureClass == null) failureClass = ex.javaClass.name
                log.warn(
                    "Document purge failed for organisation {} object {}: {}",
                    candidate.organisationId,
                    candidate.id,
                    ex.javaClass.name,
                )
            }
            if (storeFailures == STORE_FAILURES_TO_STOP) {
                log.warn("Document purge stopped early: the document store cannot be used")
                break
            }
        }
        return DocumentPurgeResult(purged, failed, failureClass)
    }

    /** Whether the store itself is the trouble, and not this one object. */
    private fun Throwable.isStoreFailure(): Boolean =
        this is ObjectStorageException && kind != IntegrationFailureKind.REJECTED

    private fun purge(
        candidate: PurgeCandidate,
        cutoff: OffsetDateTime,
    ): Boolean =
        TenantDataScope.within(candidate.organisationId) {
            transaction.execute {
                // An abandoned upload's key is still live: destroy it with the object. Sealed
                // before the row lock, the order a re-key takes them.
                val destroyed =
                    if (candidate.status == StoredObjectStatus.PENDING) {
                        cipher.encrypt(
                            candidate.organisationId,
                            objectKeyContext(candidate.id),
                            ByteArray(0),
                        )
                    } else {
                        null
                    }
                val row = objects.lockPurgeable(candidate.organisationId, candidate.id, cutoff)
                if (row != null) {
                    storage.delete(row.storageKey)
                    objects.markPurged(row.organisationId, row.id, destroyed, SystemActor.ID)
                }
                row != null
            }
        }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(DocumentPurge::class.java)
        const val SECONDS_PER_HOUR = 3_600L
        const val STORE_FAILURES_TO_STOP = 3
    }
}
