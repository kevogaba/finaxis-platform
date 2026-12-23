package com.finaxis.platform.common.documents

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.concurrent.Semaphore

/**
 * The bound on uploads in flight. Each upload holds two pool connections (the caller's and the one
 * that commits the `PENDING` row), so as many uploads as the pool has connections would each wait
 * for a second one that none can get. A start with `max-concurrent-uploads` not below the pool size
 * is refused.
 */
@Component
class DocumentUploadLimit(
    properties: DocumentProperties,
    @Value("\${spring.datasource.hikari.maximum-pool-size:$HIKARI_DEFAULT_POOL_SIZE}")
    poolSize: Int,
) {
    private val permits = Semaphore(properties.maxConcurrentUploads)

    init {
        require(properties.maxConcurrentUploads < poolSize) {
            "finaxis.documents.max-concurrent-uploads (${properties.maxConcurrentUploads}) must " +
                "be below spring.datasource.hikari.maximum-pool-size ($poolSize)"
        }
    }

    /** Takes a permit without waiting; `false` when none is free. */
    fun tryAcquire(): Boolean = permits.tryAcquire()

    /** Returns a permit. */
    fun release() = permits.release()

    private companion object {
        /** HikariCP's own default, in force when the property is unset. */
        const val HIKARI_DEFAULT_POOL_SIZE = 10
    }
}
