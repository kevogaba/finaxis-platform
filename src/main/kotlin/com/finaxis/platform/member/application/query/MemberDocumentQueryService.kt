package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.documents.StoredDocument
import com.finaxis.platform.common.documents.StoredDocumentFacts
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.MemberSummary
import com.finaxis.platform.member.application.documentAuditFacts
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A member's current documents and the version a change to them must name. */
data class MemberDocumentSet(
    val memberId: UUID,
    val rowVersion: Long,
    val documents: List<VisibleMemberDocument>,
)

/** One document as the caller may see it. */
data class VisibleMemberDocument(
    /** Its metadata, without a payment reference the caller may not see. */
    val document: MemberDocument,
    /** True when a payment reference is recorded and left out. */
    val referenceWithheld: Boolean,
    /** The kind and size of its file; null when the store no longer holds it. */
    val file: StoredDocumentFacts?,
    /** Whether the caller may open the file now. */
    val mayOpen: Boolean,
)

/**
 * The gated reads of a member's documents (ADR 0030 point 5): `member.view` tenant-wide or at the
 * member's home branch. A payment reference is shown only to the member's author and to a holder of
 * `member_document.view` at that branch. Opening any file but the photo or the signature also needs
 * `member_document.view` at that branch, and is audited before the bytes are handed out; a draft's
 * author may open its files without the code, to check what they attached.
 */
@Service
class MemberDocumentQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
    private val auditService: AuditService,
) {
    /** The metadata of [memberId]'s current documents, read from one snapshot. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun documents(
        actor: MemberActor,
        memberId: UUID,
    ): MemberDocumentSet {
        val visibility = viewVisibility(actor)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return MemberDocumentSet(
            memberId = member.id,
            rowVersion = member.rowVersion,
            documents = visibleDocuments(actor, member),
        )
    }

    private fun visibleDocuments(
        actor: MemberActor,
        member: MemberSummary,
    ): List<VisibleMemberDocument> {
        val held = documents.current(actor.organisationId, member.id)
        val facts = files.describe(actor.organisationId, held.map { it.storedObjectId })
        val author = member.createdBy == actor.actorId
        val scans = mayOpenScans(actor, member.homeBranchId)
        return held.map {
            val withheld = it.paymentReference != null && !author && !scans
            VisibleMemberDocument(
                document = if (withheld) it.copy(paymentReference = null) else it,
                referenceWithheld = withheld,
                file = facts[it.storedObjectId],
                mayOpen =
                    it.type.openToViewers || scans ||
                        (author && member.status == MemberStatus.DRAFT),
            )
        }
    }

    private fun mayOpenScans(
        actor: MemberActor,
        branchId: UUID,
    ): Boolean {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.DOCUMENT_VIEW,
            )
        val restriction = visibility.restriction
        return !visibility.isNone && (restriction == null || branchId in restriction)
    }

    /**
     * The file of a current document. It opens no transaction: the object is read from storage
     * without holding a connection. The opening's audit row is written in a transaction of its
     * own, and if it cannot be written the read fails.
     */
    @GatedRead
    fun content(
        actor: MemberActor,
        memberId: UUID,
        documentId: UUID,
    ): StoredDocument {
        val visibility = viewVisibility(actor)
        val member =
            members.find(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val document =
            documents
                .current(actor.organisationId, member.id)
                .firstOrNull { it.id == documentId }
                ?: throw ResourceNotFoundException()
        val ownDraft = member.createdBy == actor.actorId && member.status == MemberStatus.DRAFT
        if (!document.type.openToViewers && !ownDraft) {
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
                    documentAuditFacts(document),
                ),
            )
        }
        return file
    }

    private fun viewVisibility(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return visibility
    }
}
