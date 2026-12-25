package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** A file as it arrived: its media type and bytes. The string form holds neither. */
class UploadedFile(
    val contentType: String,
    val content: ByteArray,
) {
    override fun toString(): String = "UploadedFile([redacted])"
}

/** A file to add to a draft member. */
class UploadMemberDocumentCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val type: MemberDocumentType,
    val expiresOn: LocalDate?,
    val file: UploadedFile,
)

/** The expiry date and payment reference a document is to hold; a null one is cleared. */
data class UpdateMemberDocumentCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val documentId: UUID,
    val rowVersion: Long,
    val expiresOn: LocalDate?,
    val paymentReference: String?,
) {
    override fun toString(): String =
        "UpdateMemberDocumentCommand(memberId=$memberId, documentId=$documentId)"
}

/** A document to take off a draft member. */
data class RemoveMemberDocumentCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val documentId: UUID,
    val rowVersion: Long,
)

/** The member at its new version and the document acted on. */
data class MemberDocumentChange(
    val member: MemberRecord,
    val documentId: UUID,
)

/**
 * Adds, changes and removes the documents of a `DRAFT` member (ADR 0062 D7), by the draft's
 * author, under the member row lock; `member.capture` at the home branch. A file replaced or
 * removed in a draft is destroyed; those of a submitted application stay.
 */
@Service
class MemberDocumentService(
    private val guard: MemberPermissionGuard,
    private val drafts: MemberDraftLock,
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
    private val recorder: MemberDocumentRecorder,
) {
    /**
     * Stores the file and records it. The draft and the room for the file are checked without a
     * lock first, so a refused caller's bytes are never kept; the file is stored before any row
     * lock ([DocumentStore]); then the draft is locked and checked again. A refusal after the
     * store rolls back and leaves a `PENDING` object that `document-purge` deletes.
     */
    @Transactional
    fun upload(command: UploadMemberDocumentCommand): MemberDocumentChange {
        val actor = command.actor
        val visibility = visibility(actor)
        val draft =
            DraftToChange(
                command.memberId,
                command.rowVersion,
                MemberAuditActions.DOCUMENT_UPLOAD,
            )
        drafts.preview(actor, visibility, draft)
        if (!command.type.uploadedWithApplication) {
            refuse(
                MemberErrors.DOCUMENT_TYPE_NOT_ALLOWED,
                "This kind of document is not added to an application.",
            )
        }
        requireDocumentExpiry(command.expiresOn)
        requireRoom(command.type, held(actor, command.memberId, command.type))
        val storedObjectId =
            files.store(
                actor.organisationId,
                command.file.content,
                command.file.contentType,
                actor.actorId,
            )
        val member = drafts.lock(actor, visibility, draft)
        val superseded = makeRoom(actor, member, command.type)
        val added =
            documents.insert(
                actor.organisationId,
                member.id,
                NewMemberDocument(command.type, storedObjectId, command.expiresOn),
                actor.actorId,
            )
        val after = drafts.touch(member, actor.actorId)
        recorder.uploaded(actor.actorId, after, added, superseded)
        return MemberDocumentChange(after, added.id)
    }

    /** Ends the current files a new one of [type] replaces, or refuses when there is no room. */
    private fun makeRoom(
        actor: MemberActor,
        member: MemberRecord,
        type: MemberDocumentType,
    ): List<MemberDocument> {
        val held = held(actor, member.id, type)
        requireRoom(type, held)
        if (!type.singleCurrent) return emptyList()
        destroy(actor, held, MemberDocumentStatus.SUPERSEDED)
        return held
    }

    private fun held(
        actor: MemberActor,
        memberId: UUID,
        type: MemberDocumentType,
    ): List<MemberDocument> =
        documents.current(actor.organisationId, memberId).filter { it.type == type }

    /** A single-file type always has room: the new file replaces the current one. */
    private fun requireRoom(
        type: MemberDocumentType,
        held: List<MemberDocument>,
    ) {
        if (type.singleCurrent || held.size < type.maximumCurrent) return
        throw ConflictException(
            code = MemberErrors.DOCUMENT_LIMIT_REACHED,
            safeDetail = "The member holds as many documents of this type as it may.",
        )
    }

    /** States a document's expiry date and, for a proof of payment, its reference. */
    @Transactional
    fun update(command: UpdateMemberDocumentCommand): MemberDocumentChange {
        val actor = command.actor
        val member =
            drafts.lock(
                actor,
                visibility(actor),
                DraftToChange(
                    command.memberId,
                    command.rowVersion,
                    MemberAuditActions.DOCUMENT_UPDATE,
                ),
            )
        val before = currentDocument(member, command.documentId)
        requireDocumentExpiry(command.expiresOn)
        val after =
            before.copy(
                expiresOn = command.expiresOn,
                paymentReference = referenceFor(before.type, command.paymentReference),
            )
        documents.update(actor.organisationId, after, actor.actorId)
        val touched = drafts.touch(member, actor.actorId)
        recorder.updated(actor.actorId, touched, before, after)
        return MemberDocumentChange(touched, after.id)
    }

    /** Removes a document from the draft and destroys its file. */
    @Transactional
    fun remove(command: RemoveMemberDocumentCommand): MemberDocumentChange {
        val actor = command.actor
        val member =
            drafts.lock(
                actor,
                visibility(actor),
                DraftToChange(
                    command.memberId,
                    command.rowVersion,
                    MemberAuditActions.DOCUMENT_REMOVE,
                ),
            )
        val document = currentDocument(member, command.documentId)
        destroy(actor, listOf(document), MemberDocumentStatus.REMOVED)
        val touched = drafts.touch(member, actor.actorId)
        recorder.removed(actor.actorId, touched, document)
        return MemberDocumentChange(touched, document.id)
    }

    private fun destroy(
        actor: MemberActor,
        held: List<MemberDocument>,
        status: MemberDocumentStatus,
    ) {
        documents.end(actor.organisationId, held.map { it.id }, status, actor.actorId)
        held.forEach {
            files.requestPurge(actor.organisationId, it.storedObjectId, actor.actorId)
        }
    }

    private fun currentDocument(
        member: MemberRecord,
        documentId: UUID,
    ): MemberDocument =
        documents
            .current(member.organisationId, member.id)
            .firstOrNull { it.id == documentId }
            ?: throw ResourceNotFoundException()

    private fun visibility(actor: MemberActor): MemberBranchVisibility =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.CAPTURE,
        )

    private fun referenceFor(
        type: MemberDocumentType,
        stated: String?,
    ): String? {
        val reference = stated?.let(FreeText::trim) ?: return null
        if (type != MemberDocumentType.PROOF_OF_PAYMENT) {
            refuse(
                MemberErrors.PAYMENT_REFERENCE_NOT_ALLOWED,
                "Only a proof of payment has a payment reference.",
            )
        }
        val acceptable =
            reference.length in 1..MAXIMUM_REFERENCE_LENGTH && FreeText.isClean(reference)
        if (!acceptable) {
            refuse(MemberErrors.PAYMENT_REFERENCE_INVALID, "The payment reference is not valid.")
        }
        return reference
    }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

    private companion object {
        const val MAXIMUM_REFERENCE_LENGTH = 100
    }
}

private val EXPIRY_DATES = LocalDate.of(1, 1, 1)..LocalDate.of(9999, 12, 31)

/** Refuses a document's expiry date outside the years the column and the API hold. */
internal fun requireDocumentExpiry(expiresOn: LocalDate?) {
    if (expiresOn != null && expiresOn !in EXPIRY_DATES) {
        throw InvalidOperationException(
            code = MemberErrors.DOCUMENT_EXPIRY_INVALID,
            safeDetail = "The expiry date is out of range.",
        )
    }
}
