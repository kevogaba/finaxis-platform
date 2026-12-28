package com.finaxis.platform.common.documents

import java.time.OffsetDateTime
import java.util.UUID

/** Where a stored object is in its life (`chk_stored_object_status`). */
enum class StoredObjectStatus {
    /** The row is committed and the upload is in flight or was abandoned. */
    PENDING,

    /** The object is written and the document is readable. */
    STORED,

    /** A purge was requested: the key is destroyed and the object awaits deletion. */
    PURGING,

    /** The object is deleted; the row stays as evidence. */
    PURGED,
}

/** What a stored object's bytes are: the plaintext's type and size, and the stored form. */
class StoredContent(
    val contentType: String,
    val sizeBytes: Long,
    val sha256: ByteArray,
    val encryptionFormat: String,
)

/** The row of `stored_object` for one document. Holds a sealed key, so its string shows none. */
class StoredObject(
    val id: UUID,
    val organisationId: UUID,
    val storageKey: String,
    val content: StoredContent,
    val objectKeyEnc: String,
    val status: StoredObjectStatus,
) {
    /** Shows the identity and state only. */
    override fun toString(): String =
        "StoredObject(id=$id, organisationId=$organisationId, status=$status)"
}

/** One row the purge job may delete. */
data class PurgeCandidate(
    val organisationId: UUID,
    val id: UUID,
    val status: StoredObjectStatus,
)

/** The persistence port of a document's life in `stored_object`. */
interface StoredObjectStore {
    /** Inserts [row], whose status is `PENDING`. */
    fun insertPending(
        row: StoredObject,
        actorId: UUID,
    )

    /** `PENDING` to `STORED`. Returns `false` when the row is not `PENDING` (or not visible). */
    fun markStored(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    ): Boolean

    /** The tenant's row, or `null`. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): StoredObject?

    /** The type and size of the tenant's `STORED` rows among [ids]. */
    fun describe(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, StoredDocumentFacts>

    /** The tenant's row, locked `FOR UPDATE` until the caller's transaction ends. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): StoredObject?

    /** Moves the row to `PURGING`, replacing its sealed key with [destroyedKey]. */
    fun markPurging(
        organisationId: UUID,
        id: UUID,
        destroyedKey: String,
        actorId: UUID,
    )
}

/** The persistence port of the purge job over `stored_object`. */
interface StoredObjectPurgeStore {
    /** The number of rows the job may purge: `PURGING`, or `PENDING` last touched before cutoff. */
    fun countPurgeable(cutoff: OffsetDateTime): Int

    /** Up to [limit] of those rows, from [offset] of their age order. */
    fun purgeable(
        cutoff: OffsetDateTime,
        limit: Int,
        offset: Int,
    ): List<PurgeCandidate>

    /**
     * The row locked `FOR UPDATE SKIP LOCKED` when it is still purgeable, else `null`: another
     * worker holds it, or it has since been stored or purged.
     */
    fun lockPurgeable(
        organisationId: UUID,
        id: UUID,
        cutoff: OffsetDateTime,
    ): StoredObject?

    /** Moves the row to `PURGED`; [destroyedKey] replaces its sealed key when given. */
    fun markPurged(
        organisationId: UUID,
        id: UUID,
        destroyedKey: String?,
        actorId: UUID,
    )
}
