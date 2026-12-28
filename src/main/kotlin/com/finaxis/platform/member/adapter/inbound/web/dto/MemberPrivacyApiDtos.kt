package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.ConsentChannel
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.application.privacy.DataSubjectRequest
import com.finaxis.platform.member.application.privacy.ExpiredRecord
import com.finaxis.platform.member.application.privacy.HeldAcknowledgement
import com.finaxis.platform.member.application.privacy.HeldDocument
import com.finaxis.platform.member.application.privacy.HeldExit
import com.finaxis.platform.member.application.privacy.HeldKycReview
import com.finaxis.platform.member.application.privacy.HeldRelatedParty
import com.finaxis.platform.member.application.privacy.HeldSignatoryChange
import com.finaxis.platform.member.application.privacy.HeldSigning
import com.finaxis.platform.member.application.privacy.HeldStatusChange
import com.finaxis.platform.member.application.privacy.HeldStatusRequest
import com.finaxis.platform.member.application.privacy.MemberConsent
import com.finaxis.platform.member.application.query.DataSubjectRequestView
import com.finaxis.platform.member.application.query.ExportedChange
import com.finaxis.platform.member.application.query.MemberDataExport
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.ConsentMethod
import com.finaxis.platform.member.domain.DataSubjectOutcome
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.DataSubjectRequestStatus
import com.finaxis.platform.member.domain.IdentificationType
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.KycReviewOutcome
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberRevisionStatus
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.VerificationStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val WORDING = 40
private const val REASON = 500
private const val CONFIRMATION = 400

/** A consent, a refusal or a withdrawal to record. */
data class RecordConsentRequest(
    @field:NotNull
    val purpose: ConsentPurpose?,
    val channel: ConsentChannel?,
    @field:NotNull
    val granted: Boolean?,
    @field:NotNull
    val method: ConsentMethod?,
    @field:NotBlank
    @field:Size(max = WORDING)
    val wordingVersion: String?,
)

/** The id of the appended consent entry. */
data class ConsentRecordedResponse(
    val id: UUID,
)

/** One consent entry. */
data class MemberConsentResponse(
    val id: UUID,
    val purpose: ConsentPurpose,
    val channel: ConsentChannel?,
    val granted: Boolean,
    val method: ConsentMethod,
    val wordingVersion: String,
    val recordedAt: Instant,
    val recordedBy: UUID,
    /** When the member gave it, where a legacy import states that. */
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val givenOn: LocalDate?,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberConsentResponse> {
    override fun personIds() = listOf(recordedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** A member's latest entry per purpose and channel, and a page of the history. */
data class MemberConsentsResponse(
    val memberId: UUID,
    val current: List<MemberConsentResponse>,
    @field:Schema(
        description =
            "The wording version the society uses now for each purpose, from its settings; a " +
                "purpose whose setting is unset has none.",
    )
    val currentWordings: Map<ConsentPurpose, String>,
    val history: ApiPage<MemberConsentResponse>,
)

/** A data-subject request to record. `due_on` is stated only where no pack states a period. */
data class OpenDataSubjectRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val kind: DataSubjectRequestKind?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val receivedOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val dueOn: LocalDate?,
)

/** How a request was answered. */
data class CompleteDataSubjectRequest(
    @field:NotNull
    val outcomeCode: DataSubjectOutcome?,
)

/** Why a request is refused. The string form holds no reason. */
data class RefuseDataSubjectRequest(
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
) {
    override fun toString(): String = "RefuseDataSubjectRequest([redacted])"
}

/**
 * The member number the approver of an erasure retypes, or an unnumbered applicant's name. The
 * string form holds neither.
 */
data class ApproveErasureRequest(
    @field:NotBlank
    @field:Size(max = CONFIRMATION)
    val confirmation: String?,
) {
    override fun toString(): String = "ApproveErasureRequest([redacted])"
}

/** The member an erasure would remove, for the approver to check. */
data class ErasureSubjectResponse(
    val memberNumber: String?,
    val displayName: String,
    val status: String,
)

/** The answer of a request mutation: ids and state only. */
data class DataSubjectMutationResponse(
    val id: UUID,
    val status: DataSubjectRequestStatus,
    val rowVersion: Long,
)

/** One data-subject request. */
data class DataSubjectRequestResponse(
    val id: UUID,
    val memberId: UUID,
    @field:Schema(description = "Null before admission.")
    val memberNumber: String?,
    val displayName: String?,
    val kind: DataSubjectRequestKind,
    val status: DataSubjectRequestStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val receivedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val dueOn: LocalDate?,
    val overdue: Boolean,
    val outcomeCode: DataSubjectOutcome?,
    val refusalReason: String?,
    val recordedBy: UUID,
    val completedBy: UUID?,
    val completedAt: Instant?,
    /** On the read of one erasure request only. */
    val subject: ErasureSubjectResponse? = null,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<DataSubjectRequestResponse> {
    override fun personIds() = listOf(recordedBy, completedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** A member whose records are past the period they are kept for. */
data class ExpiredRecordResponse(
    val memberId: UUID,
    @field:Schema(description = "Null for an applicant who was never admitted.")
    val memberNumber: String?,
    val displayName: String,
    val memberStatus: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val closedOn: LocalDate,
)

/** The period the regulatory pack gives to answer a request. */
data class DataSubjectResponsePeriodResponse(
    @field:Schema(
        description = "Null where no pack states one: a new request then needs a `due_on`.",
    )
    val responseDays: Long?,
)

/** The register entry of an export. */
data class ExportedMemberResponse(
    val id: UUID,
    val memberNumber: String?,
    val memberType: String,
    val status: String,
    val statusReason: String?,
    val homeBranchId: UUID,
    val displayName: String,
    val preferredLanguage: String,
    val mandateRule: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val admittedOn: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val exitedOn: LocalDate?,
    val importedExitReason: String?,
    val createdAt: Instant,
    val person: MemberPersonResponse?,
)

/** An identifier in full; `ended_at` marks a replaced one. */
data class ExportedIdentifierResponse(
    val identifierType: IdentifierType,
    val value: String,
    val verificationStatus: VerificationStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val expiresOn: LocalDate?,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** A check made of one of the member's identifiers. */
data class ExportedVerificationResponse(
    val identifierType: IdentifierType,
    val source: String,
    val outcome: String,
    val documentSeen: String?,
    val externalReference: String?,
    val fallbackReason: String?,
    val verifiedAt: Instant,
)

/** An address, current or ended. */
data class ExportedAddressResponse(
    val address: MemberAddressResponse,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** A related person; their contacts and identification number are masked. */
data class ExportedRelatedPartyResponse(
    val relationKind: RelationKind,
    val fullName: String,
    val relationship: String,
    val contact: String?,
    val allocationPercent: BigDecimal?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val dateOfBirth: LocalDate?,
    val guardianName: String?,
    val guardianContact: String?,
    val identificationType: IdentificationType?,
    val identificationNumber: String?,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** An employment, current or ended. */
data class ExportedEmploymentResponse(
    val employerId: UUID,
    val employerCode: String,
    val employerName: String,
    val payrollNumber: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val fromDate: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val toDate: LocalDate?,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** A document's metadata, current or ended; the file itself is not in an export. */
data class ExportedDocumentResponse(
    val documentType: MemberDocumentType,
    val status: MemberDocumentStatus,
    val paymentReference: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val expiresOn: LocalDate?,
    val recordedAt: Instant,
    val endedAt: Instant?,
) {
    internal companion object {
        fun of(held: HeldDocument) =
            ExportedDocumentResponse(
                held.type,
                held.status,
                held.paymentReference,
                held.expiresOn,
                held.recordedAt,
                held.endedAt,
            )
    }
}

/**
 * A signing relation: [memberId] is the signatory of the member, or the member they sign for.
 */
data class ExportedSignatoryResponse(
    val memberId: UUID,
    val role: String,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/**
 * The member's role as a signatory in a change proposed for [memberId]; a side that does not name
 * them has none.
 */
data class ExportedSignatoryChangeResponse(
    val memberId: UUID,
    val status: MemberRevisionStatus,
    val proposedAt: Instant,
    val decidedAt: Instant?,
    val oldRole: String?,
    val newRole: String?,
) {
    internal companion object {
        fun of(held: HeldSignatoryChange) =
            ExportedSignatoryChangeResponse(
                held.memberId,
                held.status,
                held.proposedAt,
                held.decidedAt,
                held.oldRole,
                held.newRole,
            )
    }
}

/** A change of the member's status. */
data class ExportedStatusChangeResponse(
    val transition: String,
    val statusFrom: String,
    val statusTo: String,
    val changedAt: Instant,
    val reason: String?,
) {
    /** Builds the entry from what is held. */
    companion object {
        /** The entry of one change of status. */
        fun of(held: HeldStatusChange) =
            ExportedStatusChangeResponse(held.transition, held.from, held.to, held.at, held.reason)
    }
}

/** A proposed change to the member, whatever became of it. */
data class ExportedChangeResponse(
    val sections: List<ChangeSection>,
    val status: MemberRevisionStatus,
    val proposedAt: Instant,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val values: MemberChangeSectionsResponse?,
)

/** A KYC review of the member, whatever became of it. */
data class ExportedKycReviewResponse(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "dd-MM-yyyy")
    val dueOn: LocalDate,
    val status: KycReviewStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "dd-MM-yyyy")
    val completedOn: LocalDate?,
    val outcome: KycReviewOutcome?,
    val returnReason: String?,
    val openedAt: Instant,
) {
    /** Builds the entry. */
    companion object {
        /** This review as served. */
        fun of(held: HeldKycReview) =
            ExportedKycReviewResponse(
                held.dueOn,
                held.status,
                held.completedOn,
                held.outcome,
                held.returnReason,
                held.openedAt,
            )
    }
}

/** A request that the member agree to something, whatever became of it. */
data class ExportedAcknowledgementResponse(
    val purpose: AcknowledgementPurpose,
    val status: AcknowledgementStatus,
    val method: AcknowledgementMethod?,
    val requestedAt: Instant,
    val expiresAt: Instant,
    val decidedAt: Instant?,
) {
    /** Builds the entry. */
    companion object {
        /** This request as served. */
        fun of(held: HeldAcknowledgement) =
            ExportedAcknowledgementResponse(
                held.purpose,
                held.status,
                held.method,
                held.requestedAt,
                held.expiresAt,
                held.decidedAt,
            )
    }
}

/** A suspension, lifting or reactivation asked for of the member. */
data class ExportedStatusRequestResponse(
    val kind: MemberStatusChangeKind,
    val status: MemberStatusRequestStatus,
    val reason: String,
    val requestedAt: Instant,
    val decidedAt: Instant?,
    val decisionReason: String?,
) {
    /** Builds the entry. */
    companion object {
        /** This request as served. */
        fun of(held: HeldStatusRequest) =
            ExportedStatusRequestResponse(
                held.kind,
                held.status,
                held.reason,
                held.requestedAt,
                held.decidedAt,
                held.decisionReason,
            )
    }
}

/** An exit of the member. */
data class ExportedExitResponse(
    val kind: String,
    val status: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "dd-MM-yyyy")
    val noticeGivenOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "dd-MM-yyyy")
    val effectiveOn: LocalDate,
    val previousStatus: String,
    val resolutionReference: String?,
    val withdrawalReason: String?,
    val requestedAt: Instant,
    val decidedAt: Instant?,
    val droppedCancellations: List<ExportedDroppedCancellationResponse>,
) {
    /** Builds the entry. */
    companion object {
        /** This exit as served. */
        fun of(held: HeldExit) =
            ExportedExitResponse(
                held.kind,
                held.status,
                held.noticeGivenOn,
                held.effectiveOn,
                held.previousStatus,
                held.resolutionReference,
                held.withdrawalReason,
                held.requestedAt,
                held.decidedAt,
                held.droppedCancellations.map {
                    ExportedDroppedCancellationResponse(
                        it.outcome,
                        it.reason,
                        it.requestedAt,
                        it.rejectionReason,
                        it.decidedAt,
                    )
                },
            )
    }
}

/** A cancellation of an exit that did not go ahead. */
data class ExportedDroppedCancellationResponse(
    val outcome: String,
    val reason: String?,
    val requestedAt: Instant,
    val rejectionReason: String?,
    val decidedAt: Instant,
)

/** Everything held of the member, answering one access request. */
data class MemberDataExportResponse(
    val member: ExportedMemberResponse,
    val identifiers: List<ExportedIdentifierResponse>,
    val verifications: List<ExportedVerificationResponse>,
    val addresses: List<ExportedAddressResponse>,
    val relatedParties: List<ExportedRelatedPartyResponse>,
    val employments: List<ExportedEmploymentResponse>,
    val documents: List<ExportedDocumentResponse>,
    val signatories: List<ExportedSignatoryResponse>,
    val signatoryFor: List<ExportedSignatoryResponse>,
    val statusHistory: List<ExportedStatusChangeResponse>,
    val consents: List<MemberConsentResponse>,
    val requests: List<DataSubjectRequestResponse>,
    val changes: List<ExportedChangeResponse>,
    val signatoryChanges: List<ExportedSignatoryChangeResponse>,
    val kycReviews: List<ExportedKycReviewResponse>,
    val statusRequests: List<ExportedStatusRequestResponse>,
    val exits: List<ExportedExitResponse>,
    val acknowledgements: List<ExportedAcknowledgementResponse>,
    @field:Schema(description = "The member's accounts, such as shares, with every entry.")
    val holdings: List<ExportedHoldingResponse>,
)

/**
 * One account of the member in the export, or a request for them that opened none (then without an
 * account number); the amounts are decimal strings of the currency.
 */
data class ExportedHoldingResponse(
    val kind: String,
    val accountNumber: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val openedOn: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val closedOn: LocalDate?,
    val currencyCode: String,
    val balance: String,
    val entries: List<ExportedHoldingEntryResponse>,
    val notes: List<String>,
) {
    /** Builds one from what a module holds. */
    companion object {
        /** This holding as served. */
        fun of(holding: MemberHolding) =
            ExportedHoldingResponse(
                kind = holding.kind,
                accountNumber = holding.accountNumber,
                openedOn = holding.openedOn,
                closedOn = holding.closedOn,
                currencyCode = holding.currencyCode,
                balance = holding.balance.toPlainString(),
                entries =
                    holding.entries.map {
                        ExportedHoldingEntryResponse(
                            it.date,
                            it.type,
                            it.amount.toPlainString(),
                            it.reason,
                        )
                    },
                notes = holding.notes,
            )
    }
}

/** One entry of an account in the export. */
data class ExportedHoldingEntryResponse(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val date: LocalDate,
    val type: String,
    val amount: String,
    val reason: String?,
)

/** This entry as served. */
fun MemberConsent.toResponse() =
    MemberConsentResponse(
        id,
        purpose,
        channel,
        granted,
        method,
        wordingVersion,
        recordedAt,
        recordedBy,
        givenOn,
    )

/** The answer of a mutation of this request. */
fun DataSubjectRequest.toMutationResponse() = DataSubjectMutationResponse(id, status, rowVersion)

/** This request as served. */
fun DataSubjectRequestView.toResponse() =
    request.toResponse(overdue).copy(
        memberNumber = member?.memberNumber,
        displayName = member?.displayName,
        subject =
            subject?.let {
                ErasureSubjectResponse(it.memberNumber, it.displayName, it.subject.status.name)
            },
    )

private fun DataSubjectRequest.toResponse(overdue: Boolean) =
    DataSubjectRequestResponse(
        id = id,
        memberId = memberId,
        memberNumber = null,
        displayName = null,
        kind = kind,
        status = status,
        receivedOn = receivedOn,
        dueOn = dueOn,
        overdue = overdue,
        outcomeCode = outcomeCode,
        refusalReason = refusalReason,
        recordedBy = createdBy,
        completedBy = completedBy,
        completedAt = completedAt,
    )

/** This record as served. */
fun ExpiredRecord.toResponse() =
    ExpiredRecordResponse(memberId, memberNumber, displayName, memberStatus, closedOn)

/** The export as served. */
fun MemberDataExport.toResponse() =
    MemberDataExportResponse(
        member = exportedMember(),
        identifiers =
            held.identifiers.map {
                val identifier = it.identifier
                ExportedIdentifierResponse(
                    identifier.type,
                    identifier.value,
                    identifier.verificationStatus,
                    identifier.expiresOn,
                    it.recordedAt,
                    it.endedAt,
                )
            },
        verifications =
            held.verifications.map {
                ExportedVerificationResponse(
                    it.identifierType,
                    it.source,
                    it.outcome,
                    it.documentSeen,
                    it.externalReference,
                    it.fallbackReason,
                    it.verifiedAt,
                )
            },
        addresses =
            held.addresses.map {
                ExportedAddressResponse(it.address.toResponse(), it.recordedAt, it.endedAt)
            },
        relatedParties = held.relatedParties.map { it.toResponse() },
        employments =
            held.employments.map {
                val employment = it.employment
                ExportedEmploymentResponse(
                    employment.employerId,
                    employment.employerCode,
                    employment.employerName,
                    employment.payrollNumber,
                    employment.fromDate,
                    employment.toDate,
                    it.recordedAt,
                    it.endedAt,
                )
            },
        documents = held.documents.map(ExportedDocumentResponse::of),
        signatories = held.signatories.map { it.toResponse() },
        signatoryFor = held.signatoryFor.map { it.toResponse() },
        statusHistory = held.statusHistory.map(ExportedStatusChangeResponse::of),
        consents = consents.map { it.toResponse() },
        requests = requests.map { it.toResponse() },
        changes = changes.map { it.toResponse() },
        signatoryChanges = held.signatoryChanges.map(ExportedSignatoryChangeResponse::of),
        kycReviews = held.kycReviews.map(ExportedKycReviewResponse::of),
        statusRequests = held.statusRequests.map(ExportedStatusRequestResponse::of),
        exits = held.exits.map(ExportedExitResponse::of),
        acknowledgements = held.acknowledgements.map(ExportedAcknowledgementResponse::of),
        holdings = holdings.map(ExportedHoldingResponse::of),
    )

private fun MemberDataExport.exportedMember(): ExportedMemberResponse =
    ExportedMemberResponse(
        id = member.id,
        memberNumber = member.memberNumber,
        memberType = member.memberType.name,
        status = member.status.name,
        statusReason = held.facts.statusReason,
        homeBranchId = member.homeBranchId,
        displayName = member.displayName,
        preferredLanguage = member.preferredLanguage,
        mandateRule = member.mandateRule?.name,
        admittedOn = held.facts.admittedOn,
        exitedOn = held.facts.exitedOn,
        importedExitReason = held.facts.importedExitReason,
        createdAt = member.createdAt,
        person = member.person?.toResponse(),
    )

private fun HeldRelatedParty.toResponse() =
    ExportedRelatedPartyResponse(
        party.kind,
        party.fullName,
        party.relationship,
        party.contact,
        party.allocationPercent,
        party.dateOfBirth,
        party.guardianName,
        party.guardianContact,
        party.identificationType,
        party.identificationNumber,
        recordedAt,
        endedAt,
    )

private fun HeldSigning.toResponse() =
    ExportedSignatoryResponse(memberId, role, recordedAt, endedAt)

private fun ExportedChange.toResponse() =
    ExportedChangeResponse(
        held.sections,
        held.status,
        held.proposedAt,
        held.decidedAt,
        held.decisionReason,
        values?.toResponse(),
    )
