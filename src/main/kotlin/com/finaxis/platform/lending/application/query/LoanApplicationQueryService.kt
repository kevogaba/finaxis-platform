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
import com.finaxis.platform.lending.application.applications.LoanApplicationErrors
import com.finaxis.platform.lending.application.applications.LoanApplicationFilter
import com.finaxis.platform.lending.application.applications.LoanApplicationQuotes
import com.finaxis.platform.lending.application.applications.LoanApplicationStore
import com.finaxis.platform.lending.application.applications.LoanAppraiser
import com.finaxis.platform.lending.application.applications.LoanDecisionDesk
import com.finaxis.platform.lending.application.applications.LoanDecisionStore
import com.finaxis.platform.lending.application.applications.LoanDocument
import com.finaxis.platform.lending.application.applications.LoanDocumentStore
import com.finaxis.platform.lending.application.applications.LoanReviewStore
import com.finaxis.platform.lending.application.applications.RouteStage
import com.finaxis.platform.lending.application.applications.RouteStageStore
import com.finaxis.platform.lending.application.applications.auditFacts
import com.finaxis.platform.lending.application.applications.requireFigures
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductName
import com.finaxis.platform.lending.application.product.LoanProductNames
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.AppraisalFigures
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanAppraisal
import com.finaxis.platform.lending.domain.LoanDecision
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.LoanQuote
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** An application with the product it is for. */
data class ListedLoanApplication(
    val application: LoanApplication,
    val product: LoanProductName,
)

/** An application with its product and its route. */
data class LoanApplicationDetail(
    val application: LoanApplication,
    val product: LoanProductName,
    val stages: List<RouteStage>,
    /** What was decided at each of them, by stage. */
    val decisions: Map<UUID, List<LoanDecision>>,
)

/** An appraisal with the figures it goes by. */
data class AppraisalDetail(
    val application: LoanApplication,
    val quote: LoanQuote,
    val appraisal: LoanAppraisal,
    val figures: AppraisalFigures,
    /** Whether it was worked out just now, and is not the one on record. */
    val provisional: Boolean,
) {
    override fun toString(): String = "AppraisalDetail(application=$application)"
}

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

/** What a list of applications shows, beside what the store filters by. */
data class LoanApplicationCriteria(
    val filter: LoanApplicationFilter = LoanApplicationFilter(),
    /** Only those not decided by the day the law gives. */
    val overdue: Boolean = false,
    /** Only those that the caller may still decide on. */
    val waitingForCaller: Boolean = false,
)

/** The gated list of loan applications: `loan.view` tenant-wide or at each one's branch. */
@Service
class LoanApplicationListQueryService(
    private val sight: LoanApplicationSight,
    private val applications: LoanApplicationStore,
    private val desk: LoanDecisionDesk,
    private val products: LoanProductNames,
    private val tenants: LendingTenantLookup,
) {
    /** A page of them, the newest first; those that wait for the caller, the most urgent first. */
    @GatedRead
    fun list(
        actor: LendingActor,
        criteria: LoanApplicationCriteria,
        page: Int,
        size: Int,
    ): LendingPage<ListedLoanApplication> {
        val visibility = sight.visibility(actor)
        requireValidPage(page, size)
        var filter = criteria.filter
        if (filter.branchId?.let(visibility::covers) == false) throw ForbiddenOperationException()
        if (criteria.overdue || criteria.waitingForCaller) {
            val today = tenants.requireBusinessDate(actor.organisationId)
            if (criteria.overdue) filter = filter.copy(overdueOn = today)
            if (criteria.waitingForCaller) {
                val reach = desk.reachOf(actor, today) ?: return LendingPage(emptyList(), 0)
                filter = filter.copy(waitingFor = reach)
            }
        }
        val organisationId = actor.organisationId
        val shown = applications.list(organisationId, filter, visibility.restriction, page, size)
        val names =
            products.ofVersions(organisationId, shown.items.map { it.productVersionId }.toSet())
        return LendingPage(
            shown.items.map { ListedLoanApplication(it, names.getValue(it.productVersionId)) },
            shown.totalItems,
        )
    }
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
    private val decisions: LoanDecisionStore,
    private val products: LoanProductNames,
    private val auditService: AuditService,
) {
    /** One application of any status with the stages of all its rounds. */
    @GatedRead
    fun get(
        actor: LendingActor,
        id: UUID,
    ): LoanApplicationDetail {
        val application = sight.find(actor, id)
        val version = application.productVersionId
        return LoanApplicationDetail(
            application,
            products.ofVersions(actor.organisationId, setOf(version)).getValue(version),
            stages.of(application),
            decisions.of(application).groupBy { it.stageId },
        )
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

/**
 * The gated reads of what a review came to. The offer needs `loan.view` at the application's
 * branch; the appraisal also `loan_finances.view`, because it shows what the applicant earns and
 * has, and each reading of it is audited.
 */
@Service
class LoanReviewQueryService(
    private val sight: LoanApplicationSight,
    private val reviews: LoanReviewStore,
    private val quotes: LoanApplicationQuotes,
    private val appraiser: LoanAppraiser,
    private val tenants: LendingTenantLookup,
    private val auditService: AuditService,
) {
    /** The offer as it was made, if there is one. */
    @GatedRead
    fun offer(
        actor: LendingActor,
        id: UUID,
    ): Pair<LoanApplication, LoanOffer> {
        val application = sight.find(actor, id)
        val offer = reviews.offer(application) ?: throw ResourceNotFoundException()
        return application to offer
    }

    /**
     * The appraisal on record; with [amount], or before there is one, what an appraisal would say
     * today. That one is for an application nobody has decided yet.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun appraisal(
        actor: LendingActor,
        id: UUID,
        amount: BigDecimal?,
    ): AppraisalDetail {
        val application = sight.find(actor, id)
        sight.requireFinances(actor, application)
        val today = tenants.requireBusinessDate(actor.organisationId)
        val stored = application.review.appraisal.takeIf { amount == null }
        if (stored == null && application.status !in UNDECIDED) {
            conflict(
                LoanApplicationErrors.WRONG_STATE,
                "The application is not in a state that allows this.",
            )
        }
        val detail =
            if (stored == null) {
                val quoted = quotes.of(application, amount ?: application.amount, today)
                val found = appraiser.appraise(application, quoted, today)
                AppraisalDetail(application, quoted.quote, found.appraisal, found.figures, true)
            } else {
                AppraisalDetail(
                    application,
                    quotes.of(application, application.amount, stored.appraisedOn).quote,
                    stored,
                    reviews.requireFigures(application),
                    false,
                )
            }
        auditService.recordIndependently(
            LendingAuditCommands.created(
                LendingAuditActions.FINANCES_VIEW,
                actor.actorId,
                application,
            ),
        )
        return detail
    }

    private companion object {
        val UNDECIDED = setOf(LoanApplicationStatus.DRAFT, LoanApplicationStatus.IN_REVIEW)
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
