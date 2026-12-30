package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanDocumentType
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The bytes of a file and the type the client says they are. */
class LoanFile(
    val content: ByteArray,
    val contentType: String,
) {
    override fun toString(): String = "LoanFile([redacted])"
}

/** An application after one of its files changed. */
data class LoanDocumentChange(
    val application: LoanApplication,
    val documentId: UUID,
)

/**
 * The files of an application (ADR 0069 N4): `loan_application.capture` at its branch. A draft's
 * files are its captor's to add and remove; what somebody decided on is never removed.
 */
@Service
class LoanDocumentService(
    private val access: LoanApplicationPermissionGuard,
    private val applicants: LoanApplicants,
    private val applications: LoanApplicationStore,
    private val documents: LoanDocumentStore,
    private val files: DocumentStore,
    private val auditService: AuditService,
) {
    /**
     * Adds a file. Everything is checked before the file is stored, which comes before any row
     * lock ([DocumentStore]), and again once the application is locked.
     */
    @Transactional
    fun add(
        actor: LendingActor,
        target: LoanApplicationTarget,
        type: LoanDocumentType,
        file: LoanFile,
    ): LoanDocumentChange {
        val addedIn =
            type.addedIn ?: invalid(
                LoanApplicationErrors.DOCUMENT_TYPE_NOT_ALLOWED,
                "This kind of file has an act of its own.",
            )
        val seen = access.find(actor, target.id)
        access.requireCurrent(seen, target, setOf(addedIn))
        requireMine(actor, seen, LendingAuditActions.DOCUMENT_ADD)
        requireRoom(seen)
        val stored =
            files.store(actor.organisationId, file.content, file.contentType, actor.actorId)
        val member = applicants.hold(actor.organisationId, seen.memberId)
        val application = access.lock(actor, target, setOf(addedIn))
        applicants.requireKept(member)
        requireRoom(application)
        val added = documents.insert(application, type, stored, actor.actorId)
        return changed(LendingAuditActions.DOCUMENT_ADD, actor, application, added)
    }

    /** Takes a file off a draft and destroys it. */
    @Transactional
    fun remove(
        actor: LendingActor,
        target: LoanApplicationTarget,
        documentId: UUID,
    ): LoanDocumentChange {
        val draft = access.lock(actor, target, setOf(LoanApplicationStatus.DRAFT))
        requireMine(actor, draft, LendingAuditActions.DOCUMENT_REMOVE)
        val document =
            documents.current(draft).firstOrNull { it.id == documentId }
                ?: throw ResourceNotFoundException()
        documents.remove(actor.organisationId, document.id, actor.actorId)
        files.requestPurge(actor.organisationId, document.storedObjectId, actor.actorId)
        return changed(LendingAuditActions.DOCUMENT_REMOVE, actor, draft, document)
    }

    /** A draft is its captor's; later files are anybody's who may capture at the branch. */
    private fun requireMine(
        actor: LendingActor,
        application: LoanApplication,
        action: String,
    ) {
        if (application.status == LoanApplicationStatus.DRAFT) {
            access.requireCaptor(actor, application, action)
        }
    }

    private fun requireRoom(application: LoanApplication) {
        if (documents.current(application).size >= MAX_DOCUMENTS) {
            conflict(
                LoanApplicationErrors.DOCUMENT_LIMIT_REACHED,
                "The application holds as many files as it may.",
            )
        }
    }

    private fun changed(
        action: String,
        actor: LendingActor,
        application: LoanApplication,
        document: LoanDocument,
    ): LoanDocumentChange {
        val after = applications.touch(application, actor.actorId)
        auditService.record(
            LendingAuditCommands.created(
                action,
                actor.actorId,
                after,
                document.auditFacts(),
            ),
        )
        return LoanDocumentChange(after, document.id)
    }

    private companion object {
        const val MAX_DOCUMENTS = 20
    }
}

/** Which file an audit row is about. */
internal fun LoanDocument.auditFacts(): Map<String, Any> =
    mapOf("documentId" to id.toString(), "documentType" to type.name)
