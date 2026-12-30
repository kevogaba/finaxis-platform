package com.finaxis.platform.lending.application.query

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.documents.StoredDocument
import com.finaxis.platform.common.documents.StoredDocumentFacts
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationFilter
import com.finaxis.platform.lending.application.applications.LoanApplicationStore
import com.finaxis.platform.lending.application.applications.LoanDocument
import com.finaxis.platform.lending.application.applications.LoanDocumentStore
import com.finaxis.platform.lending.application.applications.RouteStage
import com.finaxis.platform.lending.application.applications.RouteStageStore
import com.finaxis.platform.lending.application.applications.auditFacts
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.util.UUID

/** An application with its route. */
data class LoanApplicationDetail(
    val application: LoanApplication,
    val stages: List<RouteStage>,
)

/** A file of an application as the caller may see it. */
data class VisibleLoanDocument(
    val document: LoanDocument,
    /** The kind and size of its file; null when the store no longer holds it. */
    val file: StoredDocumentFacts?,
)

/** An application's files and whether the caller may open them. */
data class LoanDocumentSet(
    val rowVersion: Long,
    val mayOpen: Boolean,
    val documents: List<VisibleLoanDocument>,
)

/** Where a caller sees applications, and who sees what an applicant said of their money. */
@Component
class LoanApplicationSight(
    private val guard: LendingPermissionGuard,
    private val applications: LoanApplicationStore,
) {
    /** Where [actor] holds `loan.view`; refuses, naming the code, when nowhere. */
    @GatedRead
    fun visibility(actor: LendingActor): LendingBranchVisibility {
        val visibility = held(actor, LendingPermissions.LOAN_VIEW)
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(LendingPermissions.LOAN_VIEW)
        }
        return visibility
    }

    /** The application, if [actor] sees its branch. */
    @GatedRead
    fun find(
        actor: LendingActor,
        id: UUID,
    ): LoanApplication {
        val visibility = visibility(actor)
        return applications
            .find(actor.organisationId, id)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /**
     * Whether [actor] may read the finances and files: `loan_finances.view` at the branch, or it
     * is a draft they wrote down.
     */
    fun seesFinances(
        actor: LendingActor,
        application: LoanApplication,
    ): Boolean =
        (
            application.status == LoanApplicationStatus.DRAFT &&
                application.capturedBy == actor.actorId
        ) || held(actor, LendingPermissions.LOAN_FINANCES_VIEW).covers(application.branchId)

    /** Requires [seesFinances]. */
    fun requireFinances(
        actor: LendingActor,
        application: LoanApplication,
    ) {
        if (!seesFinances(actor, application)) {
            throw MissingPermissionException(LendingPermissions.LOAN_FINANCES_VIEW)
        }
    }

    private fun held(
        actor: LendingActor,
        permission: String,
    ): LendingBranchVisibility =
        guard.branchVisibility(actor.actorId, actor.organisationId, permission)
}

/**
 * The gated reads of loan applications (ADR 0030 point 5): `loan.view` tenant-wide or at the
 * application's branch. What the applicant earns and owes also needs `loan_finances.view`, and
 * each reading of it is audited.
 */
@Service
class LoanApplicationQueryService(
    private val sight: LoanApplicationSight,
    private val applications: LoanApplicationStore,
    private val stages: RouteStageStore,
    private val tenants: LendingTenantLookup,
    private val auditService: AuditService,
) {
    /** A page of applications, the newest first; with [overdue] only those not decided in time. */
    @GatedRead
    fun list(
        actor: LendingActor,
        filter: LoanApplicationFilter,
        overdue: Boolean,
        page: Int,
        size: Int,
    ): LendingPage<LoanApplication> {
        val visibility = sight.visibility(actor)
        requireValidPage(page, size)
        if (filter.branchId?.let(visibility::covers) == false) throw ForbiddenOperationException()
        val asked =
            if (overdue) {
                filter.copy(overdueOn = tenants.requireBusinessDate(actor.organisationId))
            } else {
                filter
            }
        return applications.list(
            actor.organisationId,
            asked,
            visibility.restriction,
            page,
            size,
        )
    }

    /** One application of any status with the stages of all its rounds. */
    @GatedRead
    fun get(
        actor: LendingActor,
        id: UUID,
    ): LoanApplicationDetail {
        val application = sight.find(actor, id)
        return LoanApplicationDetail(application, stages.of(application))
    }

    /** What the applicant said of their finances; recorded before it is handed out. */
    @GatedRead
    fun finances(
        actor: LendingActor,
        id: UUID,
    ): Pair<LoanApplication, ApplicantFinances> {
        val application = sight.find(actor, id)
        sight.requireFinances(actor, application)
        val finances = applications.finances(application)
        auditService.recordIndependently(
            LendingAuditCommands.created(
                LendingAuditActions.FINANCES_VIEW,
                actor.actorId,
                application,
            ),
        )
        return application to finances
    }
}

/** The gated reads of an application's files. */
@Service
class LoanDocumentQueryService(
    private val sight: LoanApplicationSight,
    private val documents: LoanDocumentStore,
    private val files: DocumentStore,
    private val auditService: AuditService,
) {
    /** The kind and size of each file, never a file. */
    @GatedRead
    fun list(
        actor: LendingActor,
        applicationId: UUID,
    ): LoanDocumentSet {
        val application = sight.find(actor, applicationId)
        val held = documents.current(application)
        val facts = files.describe(actor.organisationId, held.map { it.storedObjectId })
        return LoanDocumentSet(
            rowVersion = application.rowVersion,
            mayOpen = sight.seesFinances(actor, application),
            documents = held.map { VisibleLoanDocument(it, facts[it.storedObjectId]) },
        )
    }

    /**
     * One file. It opens no transaction, so no connection is held while the object is read, and
     * the opening is recorded in a transaction of its own before the bytes are handed out.
     */
    @GatedRead
    fun content(
        actor: LendingActor,
        applicationId: UUID,
        documentId: UUID,
    ): StoredDocument {
        val application = sight.find(actor, applicationId)
        sight.requireFinances(actor, application)
        val document =
            documents.current(application).firstOrNull { it.id == documentId }
                ?: throw ResourceNotFoundException()
        val file = files.read(actor.organisationId, document.storedObjectId)
        auditService.recordIndependently(
            LendingAuditCommands.created(
                LendingAuditActions.DOCUMENT_VIEW,
                actor.actorId,
                application,
                document.auditFacts(),
            ),
        )
        return file
    }
}
