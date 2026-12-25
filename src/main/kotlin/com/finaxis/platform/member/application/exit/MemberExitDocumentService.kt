package com.finaxis.platform.member.application.exit

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentRecorder
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.NewMemberDocument
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberExitKind
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.exitKindEvidencedBy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The exit at its new version and the file attached. */
data class MemberExitDocumentResult(
    val exit: MemberExit,
    val documentId: UUID,
)

/**
 * Attaches the evidence of an exit: the death record of a death, the signed request of a voluntary
 * exit (decision 45). `member_status.change` at the home branch. An exit holds one file of its
 * kind; a new one replaces and destroys it. It is not counted against the type's limit, and a
 * change to the member cannot replace it.
 */
@Service
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
class MemberExitDocumentService(
    private val guard: MemberPermissionGuard,
    private val locks: MemberExitLock,
    private val members: MemberStore,
    private val exits: MemberExitStore,
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
    private val recorder: MemberDocumentRecorder,
) {
    /**
     * Stores the file and records it. The exit is checked without a lock first, so a refused
     * caller's bytes are never kept; the file is stored before any row lock ([DocumentStore]);
     * then both rows are locked and checked again.
     */
    @Transactional
    fun upload(
        command: MemberExitActCommand,
        type: MemberDocumentType,
        file: UploadedFile,
    ): MemberExitDocumentResult {
        val actor = command.actor
        preview(command, type)
        val storedObjectId =
            files.store(actor.organisationId, file.content, file.contentType, actor.actorId)
        val hand = locks.lock(command, changeVisibility(actor))
        requireEvidenceOf(type, hand.exit.kind)
        val replaced = replaced(hand, type)
        documents.end(
            actor.organisationId,
            replaced.map { it.id },
            MemberDocumentStatus.SUPERSEDED,
            actor.actorId,
        )
        replaced.forEach {
            files.requestPurge(actor.organisationId, it.storedObjectId, actor.actorId)
        }
        val added =
            documents.insert(
                actor.organisationId,
                hand.member.id,
                NewMemberDocument(type, storedObjectId, null),
                actor.actorId,
            )
        val written =
            exits.write(
                hand.exit,
                if (type == MemberDocumentType.DEATH_RECORD) {
                    hand.exit.copy(deathRecordDocumentId = added.id)
                } else {
                    hand.exit.copy(signedFormDocumentId = added.id)
                },
                actor.actorId,
            )
        recorder.uploaded(actor.actorId, hand.member, added, replaced)
        return MemberExitDocumentResult(written, added.id)
    }

    private fun preview(
        command: MemberExitActCommand,
        type: MemberDocumentType,
    ) {
        val actor = command.actor
        val visibility = changeVisibility(actor)
        val member =
            members.find(actor.organisationId, command.memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val exit =
            exits.find(actor.organisationId, member.id, command.exitId)
                ?: throw ResourceNotFoundException()
        locks.requireUnchanged(exit, command.rowVersion)
        requireEvidenceOf(type, exit.kind)
    }

    private fun changeVisibility(actor: MemberActor) =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.STATUS_CHANGE,
        )

    private fun requireEvidenceOf(
        type: MemberDocumentType,
        kind: MemberExitKind,
    ) {
        if (exitKindEvidencedBy(type) != kind) {
            throw InvalidOperationException(
                code = MemberErrors.EXIT_EVIDENCE_NOT_ALLOWED,
                safeDetail = "This kind of document is not evidence of this exit.",
            )
        }
    }

    private fun replaced(
        hand: ExitInHand,
        type: MemberDocumentType,
    ): List<MemberDocument> {
        val linked =
            if (type == MemberDocumentType.DEATH_RECORD) {
                hand.exit.deathRecordDocumentId
            } else {
                hand.exit.signedFormDocumentId
            }
        return documents
            .current(hand.member.organisationId, hand.member.id)
            .filter { it.id == linked }
    }
}
