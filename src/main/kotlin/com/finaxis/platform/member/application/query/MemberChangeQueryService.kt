package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.documents.StoredDocument
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.change.ChangeMask
import com.finaxis.platform.member.application.change.MemberChangeDiff
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.MemberRevision
import com.finaxis.platform.member.application.change.MemberRevisionPage
import com.finaxis.platform.member.application.change.QueuedRevisionPage
import com.finaxis.platform.member.application.change.RevisionQueueSearch
import com.finaxis.platform.member.application.change.changeAuditFacts
import com.finaxis.platform.member.application.change.diff
import com.finaxis.platform.member.application.documentAuditFacts
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberRevisionStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A proposed file and the current documents it is to replace. */
data class ProposedDocument(
    val document: MemberDocument,
    val replaces: List<MemberDocument>,
)

/**
 * One change in full: its row, the values (null once the member is erased), the files still
 * proposed with it and the names behind the ids in the values.
 */
data class MemberChangeDetail(
    val revision: MemberRevision,
    val changes: MemberChangeDiff?,
    val documents: List<ProposedDocument>,
    val names: MemberChangeNames = MemberChangeNames(),
    /** What a pending change still needs; null once it is decided or its values are gone. */
    val readiness: UpkeepReadiness? = null,
)

/**
 * The gated reads of changes to admitted members: `member.view` tenant-wide or at the member's
 * current home branch, as [MemberQueryService]. No list opens an envelope. In a detail,
 * identifiers, related parties' contacts and numbers and payroll numbers are masked; the proposer
 * alone sees the new values whole while the change waits, having stated them.
 */
@Service
class MemberChangeQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val reads: MemberChangeReads,
    private val files: DocumentStore,
    private val auditService: AuditService,
) {
    private val revisions = reads.revisions
    private val documents = reads.documents

    /** A page of the member's changes, newest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberRevisionPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return revisions.ofMember(actor.organisationId, member.id, page, size)
    }

    /** A page of the changes in [status] of the members the caller may see, oldest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun queue(
        actor: MemberActor,
        status: MemberRevisionStatus,
        page: Int,
        size: Int,
    ): QueuedRevisionPage {
        val visibility = requireView(actor)
        requireValidPage(page, size)
        return revisions.queue(
            RevisionQueueSearch(
                actor.organisationId,
                visibility.restriction,
                status,
                page,
                size,
            ),
        )
    }

    /** One change with its values and proposed files, read from one snapshot. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun detail(
        actor: MemberActor,
        memberId: UUID,
        changeId: UUID,
    ): MemberChangeDetail {
        val visibility = requireView(actor)
        val member =
            members.find(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val revision =
            revisions.find(actor.organisationId, member.id, changeId)
                ?: throw ResourceNotFoundException()
        val pending = revision.status == MemberRevisionStatus.PENDING
        val own = pending && revision.proposedBy == actor.actorId
        val payload = revisions.payload(actor.organisationId, revision.id)
        val proposed = proposedDocuments(actor, revision, payload)
        val changes = payload?.diff(ChangeMask.ALL, if (own) ChangeMask.NONE else ChangeMask.ALL)
        return MemberChangeDetail(
            revision = revision,
            changes = changes,
            documents = proposed,
            names =
                changes?.let {
                    reads.names.namesOf(actor.organisationId, it, visibility.restriction)
                }
                    ?: MemberChangeNames(),
            readiness =
                payload
                    ?.takeIf { pending }
                    ?.let {
                        reads.readiness.of(member, it, proposed.map { file -> file.document })
                    },
        )
    }

    /** Each proposed file with what approval would supersede for it, as far as still current. */
    private fun proposedDocuments(
        actor: MemberActor,
        revision: MemberRevision,
        payload: MemberChangePayload?,
    ): List<ProposedDocument> {
        val proposed = documents.proposed(actor.organisationId, revision.id)
        if (proposed.isEmpty()) return emptyList()
        val current = documents.current(actor.organisationId, revision.memberId)
        return proposed.map { file ->
            val named = payload?.replacedBy(listOf(file.id)).orEmpty()
            // A photo or signature also takes the current one's place without naming it.
            ProposedDocument(
                file,
                current.filter {
                    it.id in named || (file.type.singleCurrent && it.type == file.type)
                },
            )
        }
    }

    /**
     * The file of one proposed document, gated and audited as a member's document is. It takes no
     * transaction around the store read.
     */
    @GatedRead
    fun content(
        actor: MemberActor,
        memberId: UUID,
        changeId: UUID,
        documentId: UUID,
    ): StoredDocument {
        val visibility = requireView(actor)
        val member =
            members.find(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val revision =
            revisions.find(actor.organisationId, member.id, changeId)
                ?: throw ResourceNotFoundException()
        val document = requireProposed(actor, revision, documentId)
        if (!document.type.openToViewers) {
            guard.requireBranchPermission(
                actor.actorId,
                actor.organisationId,
                member.homeBranchId,
                MemberPermissions.DOCUMENT_VIEW,
            )
        }
        val file = files.read(actor.organisationId, document.storedObjectId)
        if (!document.type.openToViewers) {
            auditService.recordIndependently(
                MemberAuditCommands.success(
                    MemberAuditActions.DOCUMENT_VIEW,
                    actor.actorId,
                    member,
                    changeAuditFacts(revision) + documentAuditFacts(document),
                ),
            )
        }
        return file
    }

    private fun requireProposed(
        actor: MemberActor,
        revision: MemberRevision,
        documentId: UUID,
    ): MemberDocument =
        documents
            .proposed(actor.organisationId, revision.id)
            .firstOrNull { it.id == documentId }
            ?: throw ResourceNotFoundException()

    private fun requireView(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }
}
