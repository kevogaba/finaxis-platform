package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.application.CreatedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanDocumentType
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanRequest
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.lending.domain.RouteStageType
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
    val statusReason: String?,
    val createdAt: Instant,
    val rowVersion: Long,
) : CreatedRecord {
    override val resourceType = "LOAN_APPLICATION"

    override fun auditFacts(): Map<String, Any> =
        mapOf(
            "applicationNumber" to number,
            "memberId" to memberId.toString(),
            "branchId" to branchId.toString(),
            "status" to status.name,
            "round" to round,
        )

    override fun toString(): String = "LoanApplication(id=$id, status=$status)"
}

/** An application to write down for a member of [branchId]. */
class NewLoanApplication(
    val organisationId: UUID,
    val memberId: UUID,
    val branchId: UUID,
    val productVersionId: UUID,
    val request: LoanRequest,
    val finances: ApplicantFinances?,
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
)

/** `loan_application` (`V140`), always within one tenant. */
interface LoanApplicationStore {
    /** Inserts a draft under the tenant's next number, which stays taken until the commit. */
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

    /** Skips whatever is open or waits. */
    fun skipRest(
        application: LoanApplication,
        actorId: UUID,
    )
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
