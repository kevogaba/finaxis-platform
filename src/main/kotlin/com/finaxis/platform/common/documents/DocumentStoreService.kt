package com.finaxis.platform.common.documents

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.RequestTooLargeException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.application.ServiceUnavailableException
import com.finaxis.platform.common.datakeys.MalformedTenantCiphertextException
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.TenantDataDecryptionException
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.TransactionLockBound
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.HexFormat
import java.util.UUID

/** The cipher context that seals one object's key: table, column and row id (ADR 0062 P8). */
fun objectKeyContext(id: UUID): String = "stored_object.object_key_enc:$id"

/** The [DocumentStore] over [ObjectStorage] and `stored_object` (#535, ADR 0062 P2). */
@Service
class DocumentStoreService(
    private val objects: StoredObjectStore,
    private val storage: ObjectStorage,
    private val cipher: TenantDataCipher,
    transactionManager: PlatformTransactionManager,
    private val uploads: DocumentUploadLimit,
    private val lockBound: TransactionLockBound,
) : DocumentStore {
    private val random = SecureRandom()
    private val newTransaction =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun store(
        organisationId: UUID,
        content: ByteArray,
        contentType: String,
        actorId: UUID,
        accepted: Set<DocumentContentType>,
    ): UUID {
        requireAcceptable(content, contentType, accepted)
        TenantDataScope.requireUsableFor(organisationId)
        if (!uploads.tryAcquire()) throw unavailable()
        return try {
            upload(organisationId, content, contentType, actorId)
        } finally {
            uploads.release()
        }
    }

    private fun upload(
        organisationId: UUID,
        content: ByteArray,
        contentType: String,
        actorId: UUID,
    ): UUID {
        val id = uuidV7()
        val storageKey =
            HexFormat.of().formatHex(
                ByteArray(STORAGE_KEY_BYTES).also(random::nextBytes),
            )
        val key = DocumentCipher.newKey()
        val sealed: ByteArray
        try {
            val aad = DocumentCipher.associatedData(organisationId, id, contentType)
            sealed = DocumentCipher.seal(key, aad, content)
            val sha256 = sha256(sealed)
            // Sealing and inserting in one transaction: the key version's lock lasts until the
            // envelope is visible to a rotation.
            committingAlone(id) {
                val row =
                    StoredObject(
                        id = id,
                        organisationId = organisationId,
                        storageKey = storageKey,
                        content =
                            StoredContent(
                                contentType,
                                content.size.toLong(),
                                sha256,
                                DocumentCipher.FORMAT,
                            ),
                        objectKeyEnc =
                            cipher.encrypt(organisationId, objectKeyContext(id), key),
                        status = StoredObjectStatus.PENDING,
                    )
                objects.insertPending(row, actorId)
            }
        } finally {
            key.fill(0)
        }
        onStorage(id) { storage.put(storageKey, sealed) }
        check(objects.markStored(organisationId, id, actorId)) {
            "Stored object $id is not PENDING, or the caller's transaction cannot see it."
        }
        return id
    }

    override fun describe(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, StoredDocumentFacts> =
        if (ids.isEmpty()) emptyMap() else objects.describe(organisationId, ids)

    override fun read(
        organisationId: UUID,
        id: UUID,
    ): StoredDocument {
        TenantDataScope.requireUsableFor(organisationId)
        val row =
            objects.find(organisationId, id)?.takeIf { it.status == StoredObjectStatus.STORED }
                ?: throw ResourceNotFoundException()
        val sealed = sealedObject(row)
        val key = openKey(row)
        val plaintext =
            try {
                val aad =
                    DocumentCipher.associatedData(organisationId, id, row.content.contentType)
                DocumentCipher.open(key, aad, sealed)
            } finally {
                key.fill(0)
            }
        return StoredDocument(plaintext ?: throw integrityFailed(id), row.content.contentType)
    }

    /** The object's bytes, checked against the row's size, hash and format. */
    private fun sealedObject(row: StoredObject): ByteArray {
        val expected = row.content.sizeBytes.toInt() + DocumentCipher.OVERHEAD_BYTES
        val sealed = onStorage(row.id) { storage.get(row.storageKey, expected + 1) }
        return sealed?.takeIf { matches(row, expected, it) } ?: throw integrityFailed(row.id)
    }

    private fun matches(
        row: StoredObject,
        expected: Int,
        sealed: ByteArray,
    ): Boolean {
        val bytesMatch =
            sealed.size == expected && MessageDigest.isEqual(sha256(sealed), row.content.sha256)
        return bytesMatch && row.content.encryptionFormat == DocumentCipher.FORMAT
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun requestPurge(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    ) {
        TenantDataScope.requireUsableFor(organisationId)
        // Sealed before the row lock, the order a re-key takes them: key version, then row.
        val destroyed = cipher.encrypt(organisationId, objectKeyContext(id), ByteArray(0))
        val row = objects.lock(organisationId, id) ?: throw ResourceNotFoundException()
        if (row.status == StoredObjectStatus.PENDING || row.status == StoredObjectStatus.STORED) {
            objects.markPurging(organisationId, id, destroyed, actorId)
        }
    }

    /**
     * Runs [write] in a transaction of its own with a bounded lock wait. The caller's transaction
     * is suspended meanwhile, so a lock it holds (the organisation row `FOR UPDATE`, which the
     * insert's foreign key needs) would otherwise be waited for forever, unseen by the database.
     */
    private fun committingAlone(
        id: UUID,
        write: () -> Unit,
    ) {
        try {
            newTransaction.executeWithoutResult {
                lockBound.applyToCurrentTransaction(INSERT_LOCK_TIMEOUT)
                write()
            }
        } catch (ex: PessimisticLockingFailureException) {
            log.warn("Stored object {} could not lock in time: {}", id, ex.javaClass.name)
            throw unavailable()
        }
    }

    private fun openKey(row: StoredObject): ByteArray {
        val opened =
            runCatching {
                cipher.decrypt(row.organisationId, objectKeyContext(row.id), row.objectKeyEnc)
            }
        // A missing or destroyed key version is the data keys' own refusal; only an envelope that
        // does not open is this document's integrity failure.
        val failure = opened.exceptionOrNull()
        if (failure != null) {
            val altered =
                failure is TenantDataDecryptionException ||
                    failure is MalformedTenantCiphertextException
            throw if (altered) integrityFailed(row.id, failure) else failure
        }
        val key = opened.getOrThrow()
        if (key.size != DocumentCipher.KEY_BYTES) {
            key.fill(0)
            throw integrityFailed(row.id)
        }
        return key
    }

    private fun requireAcceptable(
        content: ByteArray,
        contentType: String,
        accepted: Set<DocumentContentType>,
    ) {
        val refusal = refusalOf(content, contentType, accepted)
        if (refusal != null) throw refusal
    }

    private fun refusalOf(
        content: ByteArray,
        contentType: String,
        accepted: Set<DocumentContentType>,
    ): ApplicationException? {
        val type = DocumentContentType.of(contentType)?.takeIf { it in accepted }
        return when {
            content.size > (type?.maximumSizeBytes ?: DocumentContentType.MAXIMUM_SIZE_BYTES) -> {
                RequestTooLargeException(
                    "document_store.too_large",
                    "A document is at most 5 MiB, and a data file 10 MiB.",
                )
            }

            content.isEmpty() -> {
                InvalidOperationException("document_store.empty", "A document is not empty.")
            }

            type == null -> {
                InvalidOperationException(
                    "document_store.type_not_allowed",
                    "A document is a JPEG, a PNG or a PDF.",
                )
            }

            !type.matches(content) -> {
                InvalidOperationException(
                    "document_store.content_mismatch",
                    "The document's bytes do not match its declared type.",
                )
            }

            else -> {
                null
            }
        }
    }

    /** Runs a storage call, answering a failure with the generic refusal and logging its class. */
    private fun <T> onStorage(
        id: UUID,
        call: () -> T,
    ): T =
        try {
            call()
        } catch (ex: ObjectStorageException) {
            log.warn("Object storage failed for stored object {}: {} {}", id, ex.kind, ex.message)
            val refusal = unavailable(ex.retryAfter)
            throw refusal
        }

    private fun unavailable(retryAfter: Duration? = null) =
        ServiceUnavailableException(
            "document_store.unavailable",
            "The document store cannot be used right now.",
            retryAfter ?: ServiceUnavailableException.DEFAULT_RETRY_AFTER,
        )

    private fun integrityFailed(
        id: UUID,
        cause: Throwable? = null,
    ): ConflictException {
        log.error(
            "Stored object {} failed its integrity check: {}",
            id,
            cause?.javaClass?.name ?: "content mismatch",
        )
        return ConflictException(
            "document_store.integrity_failed",
            "The stored document could not be verified.",
        )
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private companion object {
        val log: Logger = LoggerFactory.getLogger(DocumentStoreService::class.java)
        const val STORAGE_KEY_BYTES = 32
        val INSERT_LOCK_TIMEOUT: Duration = Duration.ofSeconds(2)
    }
}
