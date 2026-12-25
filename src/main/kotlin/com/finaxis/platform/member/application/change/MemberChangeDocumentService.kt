package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.NewMemberDocument
import com.finaxis.platform.member.application.documentAuditFacts
import com.finaxis.platform.member.application.requireDocumentExpiry
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.domain.CHANGEABLE_STATUSES
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.attachableToChange
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The change at its new version and the file acted on. */
data class MemberChangeDocumentResult(
    val revision: MemberRevision,
    val documentId: UUID,
)

/**
 * Attaches files to a pending change and takes them off again, by its proposer (ADR 0062 D7,
 * P12). A file stays `PROPOSED`, outside the member's documents, until the change is applied; one
 * replaced or removed is destroyed. Each act bumps the change's version, so a decision names the
 * files its maker saw.
 */
@Service
@Suppress("LongParameterList") // The collaborators of two acts; each is used directly.
class MemberChangeDocumentService(
    private val guard: MemberPermissionGuard,
    private val locks: MemberChangeLock,
    private val revisions: MemberRevisionStore,
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
    private val replacements: MemberChangeReplacements,
    private val auditService: AuditService,
) {
    /**
     * Stores the file and records it. The change and the room for the file are checked without a
     * lock first, so a refused caller's bytes are never kept; the file is stored before any row
     * lock ([DocumentStore]); then the member and change are locked and checked again.
     */
    @Transactional
    fun upload(command: UploadChangeDocumentCommand): MemberChangeDocumentResult {
        val act = command.act
        val actor = act.actor
        val seen = locks.preview(act, MemberPermissions.CAPTURE)
        requireAttachable(act, seen)
        if (!command.type.attachableToChange) {
            refuse(
                MemberErrors.DOCUMENT_TYPE_NOT_ALLOWED,
                "This kind of document is not attached to a change.",
            )
        }
        requireDocumentExpiry(command.expiresOn)
        requireRoom(seen, command, held(seen, command.type))
        val storedObjectId =
            files.store(
                actor.organisationId,
                command.file.content,
                command.file.contentType,
                actor.actorId,
            )
        val hand = locks.lock(act, MemberPermissions.CAPTURE)
        requireAttachable(act, hand)
        val proposed = held(hand, command.type)
        requireRoom(hand, command, proposed)
        val dropped = if (command.type.singleCurrent) proposed else emptyList()
        destroy(actor.organisationId, dropped, MemberDocumentStatus.SUPERSEDED, actor.actorId)
        val added =
            documents.insertProposed(
                actor.organisationId,
                hand.member.id,
                hand.revision.id,
                NewMemberDocument(command.type, storedObjectId, command.expiresOn),
                actor.actorId,
            )
        val touched =
            write(
                hand,
                dropped,
                DocumentReplacement(added.id, command.replaces.sorted()),
                actor.actorId,
            )
        return finish(
            MemberAuditActions.CHANGE_DOCUMENT_UPLOAD,
            actor.actorId,
            ChangeInHand(hand.member, touched),
            added,
        )
    }

    /** Takes a file off a pending change and destroys it. */
    @Transactional
    fun remove(
        command: MemberChangeActCommand,
        documentId: UUID,
    ): MemberChangeDocumentResult {
        val actorId = command.actor.actorId
        val hand = locks.lock(command, MemberPermissions.CAPTURE)
        locks.requirePending(hand.revision, command.rowVersion)
        locks.requireProposer(actorId, hand, MemberAuditActions.CHANGE_DOCUMENT_REMOVE)
        val document =
            documents
                .proposed(command.actor.organisationId, hand.revision.id)
                .firstOrNull { it.id == documentId }
                ?: throw ResourceNotFoundException()
        destroy(
            command.actor.organisationId,
            listOf(document),
            MemberDocumentStatus.REMOVED,
            actorId,
        )
        val touched = write(hand, listOf(document), null, actorId)
        return finish(
            MemberAuditActions.CHANGE_DOCUMENT_REMOVE,
            actorId,
            ChangeInHand(hand.member, touched),
            document,
        )
    }

    /**
     * The change at its next version: its payload re-sealed when the files it names as replaced
     * differ, and only touched otherwise.
     */
    private fun write(
        hand: ChangeInHand,
        removed: List<MemberDocument>,
        added: DocumentReplacement?,
        actorId: UUID,
    ): MemberRevision {
        val held = revisions.payload(hand.member.organisationId, hand.revision.id)
        val written = held?.withReplacements(removed.map { it.id }, added)
        return if (written == null || written == held) {
            revisions.touch(hand.revision, actorId)
        } else {
            revisions.amend(hand.revision, written, actorId)
        }
    }

    private fun finish(
        action: String,
        actorId: UUID,
        hand: ChangeInHand,
        document: MemberDocument,
    ): MemberChangeDocumentResult {
        auditService.record(
            MemberAuditCommands.success(
                action,
                actorId,
                hand.member,
                changeAuditFacts(hand.revision) + documentAuditFacts(document),
            ),
        )
        return MemberChangeDocumentResult(hand.revision, document.id)
    }

    /**
     * The proposer's pending change, which declared files, on a member who can still be changed;
     * a move also needs the permission at the new branch, as the proposal did.
     */
    private fun requireAttachable(
        command: MemberChangeActCommand,
        hand: ChangeInHand,
    ) {
        val actor = command.actor
        locks.requirePending(hand.revision, command.rowVersion)
        locks.requireProposer(actor.actorId, hand, MemberAuditActions.CHANGE_DOCUMENT_UPLOAD)
        if (ChangeSection.DOCUMENTS !in hand.revision.sections) {
            throw ConflictException(
                code = MemberErrors.CHANGE_DOCUMENTS_NOT_DECLARED,
                safeDetail = "The change was proposed without files.",
            )
        }
        hand.member.requireNotErased()
        if (hand.member.status !in CHANGEABLE_STATUSES) {
            throw ConflictException(
                code = MemberErrors.CHANGE_NOT_ALLOWED,
                safeDetail =
                    "Only an active, dormant, suspended or exiting member is changed.",
            )
        }
        if (ChangeSection.HOME_BRANCH in hand.revision.sections) {
            revisions.payload(actor.organisationId, hand.revision.id)?.homeBranch?.let {
                guard.requireBranchPermission(
                    actor.actorId,
                    actor.organisationId,
                    it.after,
                    MemberPermissions.CAPTURE,
                )
            }
        }
    }

    private fun held(
        hand: ChangeInHand,
        type: MemberDocumentType,
    ): List<MemberDocument> =
        documents
            .proposed(hand.member.organisationId, hand.revision.id)
            .filter { it.type == type }

    /** What the file names as replaced is current, and the member has room for the file. */
    private fun requireRoom(
        hand: ChangeInHand,
        command: UploadChangeDocumentCommand,
        proposed: List<MemberDocument>,
    ) {
        replacements.requireAttachable(
            hand.member,
            command.type,
            command.replaces,
            proposed,
            checkNotNull(revisions.payload(hand.member.organisationId, hand.revision.id)),
        )
    }

    private fun destroy(
        organisationId: UUID,
        held: List<MemberDocument>,
        status: MemberDocumentStatus,
        actorId: UUID,
    ) {
        documents.endProposed(organisationId, held.map { it.id }, status, actorId)
        held.forEach { files.requestPurge(organisationId, it.storedObjectId, actorId) }
    }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)
}
