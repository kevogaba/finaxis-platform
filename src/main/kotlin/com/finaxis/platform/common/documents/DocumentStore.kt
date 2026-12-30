package com.finaxis.platform.common.documents

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ServiceUnavailableException
import java.nio.ByteBuffer
import java.util.UUID

/** A document read back: the plaintext bytes and the content type they were stored as. */
class StoredDocument(
    val content: ByteArray,
    val contentType: String,
) {
    /** Never shows the bytes: they are a tenant's document. */
    override fun toString(): String = "StoredDocument(contentType=$contentType, content=[redacted])"
}

/** What is known of a stored document without reading it. */
data class StoredDocumentFacts(
    val contentType: String,
    val sizeBytes: Long,
)

/**
 * Keeps a tenant's documents encrypted in object storage (#535, ADR 0062 P2). Every operation runs
 * inside the tenant's own `TenantDataScope` or request context and reads by tenant **and** id, so
 * one tenant's document is unknown to another. It asks no permission: the caller authorises.
 */
interface DocumentStore {
    /**
     * Stores [content] for [organisationId] and returns the document id: 1 byte to 5 MiB (10 MiB
     * for a data file), of one of the [accepted] types, JPEG, PNG and PDF unless the caller says
     * otherwise, and the bytes must be of their declared [contentType].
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
        accepted: Set<DocumentContentType> = DocumentContentType.DOCUMENTS,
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
     * The content type and size of each `STORED` document among [ids] of [organisationId], in one
     * read and without opening any; an unknown or purged one is absent.
     */
    fun describe(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, StoredDocumentFacts>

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

/** 10 MiB: the deduction list of one employer with 98,000 people (#584). */
private const val MAXIMUM_DATA_FILE_BYTES = 10 * 1024 * 1024

/** The closed list of content types a document may have, with what the bytes of each must be. */
enum class DocumentContentType(
    val mediaType: String,
    magic: String?,
    /** The largest one, in plaintext bytes; also a `CHECK` of `V137`. */
    val maximumSizeBytes: Int = MAXIMUM_SIZE_BYTES,
) {
    JPEG("image/jpeg", "\u00FF\u00D8\u00FF"),
    PNG("image/png", "\u0089PNG\r\n\u001A\n"),
    PDF("application/pdf", "%PDF-"),

    /** UTF-8 text with no NUL byte; only the member import accepts it (#549). */
    CSV("text/csv", null),

    /**
     * Text of any encoding, which holds no NUL byte: a statement (#571), and the payout and
     * check-off files the platform writes (#572, #575). No upload of a document takes it.
     */
    DATA_FILE("application/octet-stream", null, MAXIMUM_DATA_FILE_BYTES),
    ;

    /** The leading bytes, one per character of [magic]; none for a text type. */
    private val signature = magic?.toByteArray(Charsets.ISO_8859_1)

    /** Whether [content] starts with this type's magic bytes, or is text for a text type. */
    fun matches(content: ByteArray): Boolean =
        signature?.let { magic ->
            content.size >= magic.size && magic.indices.all { content[it] == magic[it] }
        } ?: (0.toByte() !in content && (this == DATA_FILE || isUtf8(content)))

    private fun isUtf8(content: ByteArray): Boolean =
        runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)) }.isSuccess

    /** The types by media type, and the size bounds every document keeps. */
    companion object {
        /** The largest document that is no data file, in plaintext bytes (5 MiB). */
        const val MAXIMUM_SIZE_BYTES = 5 * 1024 * 1024

        /** What an uploaded document may be: a picture or a PDF. */
        val DOCUMENTS = setOf(JPEG, PNG, PDF)

        /** The type named [mediaType], or `null` when the store does not know it. */
        fun of(mediaType: String): DocumentContentType? =
            entries.firstOrNull { it.mediaType == mediaType }
    }
}
