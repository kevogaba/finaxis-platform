package com.finaxis.platform.common.documents

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ServiceUnavailableException
import java.util.UUID

/** A document read back: the plaintext bytes and the content type they were stored as. */
class StoredDocument(
    val content: ByteArray,
    val contentType: String,
) {
    /** Never shows the bytes: they are a tenant's document. */
    override fun toString(): String = "StoredDocument(contentType=$contentType, content=[redacted])"
}

/**
 * Keeps a tenant's documents encrypted in object storage (#535, ADR 0062 P2). Every operation runs
 * inside the tenant's own `TenantDataScope` or request context and reads by tenant **and** id, so
 * one tenant's document is unknown to another. It asks no permission: the caller authorises.
 */
interface DocumentStore {
    /**
     * Stores [content] for [organisationId] and returns the document id. JPEG, PNG and PDF only,
     * 1 byte to 5 MiB, and the bytes must start as their declared [contentType] does.
     *
     * **Call it first in the caller's transaction, before any row lock.** It requires a
     * transaction. The row is committed `PENDING` on a second connection, the bytes are written to
     * storage, and the row is marked `STORED` in the caller's transaction, so a rollback leaves a
     * `PENDING` row that the purge job removes. A caller transaction that has already taken a
     * snapshot (`REPEATABLE_READ`, `SERIALIZABLE`) cannot see the new row and the call fails.
     * Concurrent uploads are bounded and refused, never queued, because each holds two pool
     * connections.
     *
     * @throws ServiceUnavailableException `document_store.unavailable` when storage fails or the
     *   store is busy.
     */
    fun store(
        organisationId: UUID,
        content: ByteArray,
        contentType: String,
        actorId: UUID,
    ): UUID

    /**
     * Reads a `STORED` document of [organisationId].
     *
     * @throws com.finaxis.platform.common.application.ResourceNotFoundException when the tenant has
     *   no stored document of that id.
     * @throws ConflictException `document_store.integrity_failed` when the object is missing or
     *   altered, or its key does not open.
     * @throws ServiceUnavailableException `document_store.unavailable` when storage fails or the
     *   store is busy.
     */
    fun read(
        organisationId: UUID,
        id: UUID,
    ): StoredDocument

    /**
     * Marks the document for deletion and destroys its key in the caller's transaction, so its
     * bytes are unreadable as soon as that commits. The purge job deletes the object. A document
     * already marked or purged is left as it is.
     *
     * @throws com.finaxis.platform.common.application.ResourceNotFoundException when the tenant has
     *   no document of that id.
     */
    fun requestPurge(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    )
}

/** The closed list of content types a document may have, with the bytes each must start with. */
enum class DocumentContentType(
    val mediaType: String,
    magic: String,
) {
    JPEG("image/jpeg", "\u00FF\u00D8\u00FF"),
    PNG("image/png", "\u0089PNG\r\n\u001A\n"),
    PDF("application/pdf", "%PDF-"),
    ;

    /** The leading bytes, one per character of [magic]. */
    private val signature = magic.toByteArray(Charsets.ISO_8859_1)

    /** Whether [content] starts with this type's magic bytes. */
    fun matches(content: ByteArray): Boolean =
        content.size >= signature.size &&
            signature.indices.all { content[it] == signature[it] }

    /** The types by media type, and the size bounds every document keeps. */
    companion object {
        /** The largest document, in plaintext bytes (5 MiB), also a `CHECK` of `V78`. */
        const val MAXIMUM_SIZE_BYTES = 5 * 1024 * 1024

        /** The type named [mediaType], or `null` when the store does not accept it. */
        fun of(mediaType: String): DocumentContentType? =
            entries.firstOrNull { it.mediaType == mediaType }
    }
}
