package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.application.CreatedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.AcceptanceMethod
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.AppraisalFigures
import com.finaxis.platform.lending.domain.LoanApplicationKind
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanAppraisal
import com.finaxis.platform.lending.domain.LoanChange
import com.finaxis.platform.lending.domain.LoanDecision
import com.finaxis.platform.lending.domain.LoanDocumentType
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.LoanRefusalCode
import com.finaxis.platform.lending.domain.LoanRequest
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.RouteStageType
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What the last submission of an application fixed. */
data class LoanSubmission(
    val submittedBy: UUID,
    val submittedOn: LocalDate,
    /** The day by which the law wants the member to hear. */
    val decideBy: LocalDate,
    /** The version of the approval policy whose stages it goes through. */
    val approvalPolicyId: UUID,
)

/** What the people who look at an application in its current round came to so far. */
data class LoanReview(
    val appraisal: LoanAppraisal? = null,
    val appraisedBy: UUID? = null,
    /** The amount everybody so far agreed to; null while it is the one asked for. */
    val approvedAmount: BigDecimal? = null,
    /** The day it was approved or refused. */
    val decidedOn: LocalDate? = null,
    val refusalCode: LoanRefusalCode? = null,
) {
    override fun toString(): String = "LoanReview(decidedOn=$decidedOn)"
}

/** The offer that was made. It is never changed. */
data class MadeOffer(
    /** What to store of a new one; null once it is stored: [LoanReviewStore.offer] reads it. */
    val content: String?,
    /** The SHA-256 digest of the content, in hexadecimal digits. */
    val digest: String,
    /** The last day on which it can be accepted. */
    val expiresOn: LocalDate,
) {
    override fun toString(): String = "MadeOffer(expiresOn=$expiresOn)"
}

/** That the applicant accepted the offer, kept when the payout comes back. */
data class LoanAcceptance(
    val method: AcceptanceMethod,
    val acceptedAt: Instant,
    /** Who wrote it down. */
    val recordedBy: UUID,
    /** Who signed for a member that is not an individual. */
    val signedByMemberIds: Set<UUID>,
)

/** A request for a loan (`loan_application`), without the applicant's finances. */
data class LoanApplication(
    override val id: UUID,
    override val organisationId: UUID,
    val number: Long,
    val memberId: UUID,
    val branchId: UUID,
    /** Who wrote it down. */
    val capturedBy: UUID?,
    val productVersionId: UUID,
    val currencyCode: String,
    val request: LoanRequest,
    val status: LoanApplicationStatus,
    /** How often it was submitted. */
    val round: Int,
    val flags: Set<LoanFlag>,
    val submission: LoanSubmission?,
    val review: LoanReview,
    val offer: MadeOffer?,
    val acceptance: LoanAcceptance?,
    val statusReason: String?,
    val createdAt: Instant,
    val rowVersion: Long,
    /** The running loan it is about; null when it asks for a new one. */
    val change: LoanChange? = null,
) : CreatedRecord {
    override val resourceType = "LOAN_APPLICATION"

    /** What it asks for. */
    val kind: LoanApplicationKind get() = change?.kind ?: LoanApplicationKind.NEW

    /** The earlier loan that its own pays off; null when it pays none off. */
    val replacedLoanId: UUID? get() = change?.takeIf { it.kind.replaces }?.loanId

    /** What its security stands for, the loan it is about included. */
    val credit: SecuredCredit get() = SecuredCredit(organisationId, id, change?.loanId)

    /**
     * The amount that is on the table, before any charge. Of an application that only gives a loan
     * another schedule, it is the most principal the loan may then have.
     */
    val amount: BigDecimal get() = review.approvedAmount ?: request.amount

    override fun auditFacts(): Map<String, Any> =
        mapOf(
            "applicationNumber" to number,
            "memberId" to memberId.toString(),
            "branchId" to branchId.toString(),
            "kind" to kind.name,
            "status" to status.name,
            "round" to round,
        )

    override fun toString(): String = "LoanApplication(id=$id, status=$status)"
}

/** An application to write down for a member of [branchId]. */
@Suppress("LongParameterList") // What the applicant said, for whom and about which loan.
class NewLoanApplication(
    val organisationId: UUID,
    val memberId: UUID,
    val branchId: UUID,
    val productVersionId: UUID,
    val request: LoanRequest,
    val finances: ApplicantFinances?,
    val change: LoanChange?,
)

/** One stage of the route of one round (`loan_application_stage`). */
data class RouteStage(
    val id: UUID,
    val round: Int,
    val sequence: Int,
    val type: RouteStageType,
    /** The stage of the policy it stands for; null for one the product asks for. */
    val policyStageId: UUID?,
    val quorum: Int,
    val status: RouteStageStatus,
    val openedAt: Instant?,
    val closedAt: Instant?,
)

/** A stage a route is to have. */
data class PlannedStage(
    val type: RouteStageType,
    val policyStageId: UUID?,
    val quorum: Int,
)

/** A file of an application (`loan_document`). */
data class LoanDocument(
    val id: UUID,
    val applicationId: UUID,
    val type: LoanDocumentType,
    val storedObjectId: UUID,
    val addedBy: UUID?,
    val addedAt: Instant,
)

/** Which applications a list shows; a null leaves the choice open. */
data class LoanApplicationFilter(
    val status: LoanApplicationStatus? = null,
    val memberId: UUID? = null,
    val branchId: UUID? = null,
    /** Only those still undecided whose last day is before this one. */
    val overdueOn: LocalDate? = null,
    /** Only those that wait for a decision at such a stage. */
    val openStage: RouteStageType? = null,
    /** Only those that this person may still decide on, the most urgent first. */
    val waitingFor: DecisionReach? = null,
)

/**
 * Where a person may decide on applications: the [stages] with the branches each is limited to
 * (null is every branch), the members whose loans are [closedTo] them, and the applications and
 * loans of others in which they have an interest, [closedCredits].
 */
data class DecisionReach(
    val actorId: UUID,
    val stages: Map<RouteStageType, Set<UUID>?>,
    val closedTo: Set<UUID>,
    val closedCredits: Set<SecuredCredit> = emptySet(),
)

/** `loan_application` (`V140`), always within one tenant. */
interface LoanApplicationStore {
    /**
     * Inserts a draft under the tenant's next number, which stays taken until the commit. A second
     * open application about one loan fails with a `DuplicateKeyException`.
     */
    fun insert(
        new: NewLoanApplication,
        capturedBy: UUID,
    ): LoanApplication

    /** One application of any status, locked `FOR UPDATE` when asked. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): LoanApplication?

    /** What the applicant said of their finances; empty when they said nothing. */
    fun finances(application: LoanApplication): ApplicantFinances

    /** Replaces what a locked draft says; with null [finances] those stay as they are. */
    fun amend(
        application: LoanApplication,
        request: LoanRequest,
        finances: ApplicantFinances?,
        actorId: UUID,
    ): LoanApplication

    /** Counts a change to something that belongs to a locked application. */
    fun touch(
        application: LoanApplication,
        actorId: UUID,
    ): LoanApplication

    /** Writes the status of a locked application and what its move fixed, as [desired] has them. */
    fun changeStatus(
        before: LoanApplication,
        desired: LoanApplication,
        actorId: UUID,
    ): LoanApplication

    /** A page of applications of [branches], or of every branch when null; the newest first. */
    fun list(
        organisationId: UUID,
        filter: LoanApplicationFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): LendingPage<LoanApplication>
}

/** What the review of an application came to, on its own row; always within one tenant. */
interface LoanReviewStore {
    /** The figures the appraisal went by; null while there is none. */
    fun figures(application: LoanApplication): AppraisalFigures?

    /** The offer as it was made; null for an application without one. */
    fun offer(application: LoanApplication): LoanOffer?

    /**
     * Writes what a locked application's review came to while it goes on, as [desired] has it.
     * [figures] are those of a new appraisal; with null they stay as they are.
     */
    fun review(
        desired: LoanApplication,
        figures: AppraisalFigures?,
        actorId: UUID,
    ): LoanApplication

    /** Up to [limit] offers after [after], by id, that could be accepted until before [today]. */
    fun lapsed(
        organisationId: UUID,
        today: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID>
}

/** `loan_application_stage` (`V140`), always within one tenant. */
interface RouteStageStore {
    /** Inserts [stages] as the route of the application's round; the first is open. */
    fun insert(
        application: LoanApplication,
        stages: List<PlannedStage>,
        actorId: UUID,
    )

    /** Every stage of every round, in order. */
    fun of(application: LoanApplication): List<RouteStage>

    /** Adds [stages], which wait, after the last one of the application's round. */
    fun append(
        application: LoanApplication,
        stages: List<PlannedStage>,
        actorId: UUID,
    )

    /** Moves [stage] to [to]. */
    fun move(
        application: LoanApplication,
        stage: RouteStage,
        to: RouteStageStatus,
        actorId: UUID,
    )

    /** Skips whatever is open or waits. */
    fun skipRest(
        application: LoanApplication,
        actorId: UUID,
    )
}

/** `loan_decision` (`V140`), always within one tenant. */
interface LoanDecisionStore {
    /** Records what one person decided, with the permission they used. */
    fun insert(
        application: LoanApplication,
        decision: LoanDecision,
        permission: String,
    ): LoanDecision

    /** Every decision of every round, the first one first. */
    fun of(application: LoanApplication): List<LoanDecision>
}

/** Turns an offer into the text that is stored, with its digest. */
interface LoanOfferCodec {
    /** [offer] as it is stored, to be accepted until [expiresOn]. */
    fun seal(
        offer: LoanOffer,
        expiresOn: LocalDate,
    ): MadeOffer
}

/** `loan_document` (`V140`), always within one tenant. */
interface LoanDocumentStore {
    /** Records a stored file. */
    fun insert(
        application: LoanApplication,
        type: LoanDocumentType,
        storedObjectId: UUID,
        actorId: UUID,
    ): LoanDocument

    /** The files that were not removed, the oldest first. */
    fun current(application: LoanApplication): List<LoanDocument>

    /** Marks a file as removed. */
    fun remove(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    )
}
