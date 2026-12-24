package com.finaxis.platform.common.documents

import com.finaxis.platform.common.integration.IntegrationException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import java.time.Duration

/** A failure of the object storage. Its message, the only part logged, is a class name. */
class ObjectStorageException(
    kind: IntegrationFailureKind,
    message: String,
    cause: Throwable? = null,
    retryAfter: Duration? = null,
) : IntegrationException(kind, message, cause, retryAfter)

/** The object storage behind the document store: opaque keys and already-encrypted bytes. */
interface ObjectStorage {
    /** Writes [content] under [key] in one request. */
    fun put(
        key: String,
        content: ByteArray,
    )

    /** The object's bytes, at most [limit] of them, or `null` when there is no such object. */
    fun get(
        key: String,
        limit: Int,
    ): ByteArray?

    /** Deletes the object. A missing object is a success. */
    fun delete(key: String)
}
