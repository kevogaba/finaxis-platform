package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberEmployment
import com.finaxis.platform.member.application.MemberIdentifier
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.KycReviewOutcome
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberRevisionStatus
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import com.finaxis.platform.member.domain.RelatedParty
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What the member row holds beside the register entry a read shows. */
data class HeldMemberFacts(
    val statusReason: String?,
    val admittedOn: LocalDate?,
    val exitedOn: LocalDate?,
    /** Why a member imported as exited left, if the file said. */
    val importedExitReason: String?,
)

/** An identifier, current or replaced. */
data class HeldIdentifier(
    val identifier: MemberIdentifier,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** A check of an identifier; who made it is staff data and is not the member's. */
data class HeldVerification(
    val identifierType: IdentifierType,
    val source: String,
    val outcome: String,
    val documentSeen: String?,
    val externalReference: String?,
    val fallbackReason: String?,
    val verifiedAt: Instant,
)

/** An address, current or ended. */
data class HeldAddress(
    val address: MemberAddress,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** A related person, current or ended. */
data class HeldRelatedParty(
    val party: RelatedParty,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** An employment, current or ended. */
data class HeldEmployment(
    val employment: MemberEmployment,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** A document's metadata, current or ended. The file itself is not in an export. */
data class HeldDocument(
    val type: MemberDocumentType,
    val status: MemberDocumentStatus,
    val paymentReference: String?,
    val expiresOn: LocalDate?,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/** A proposed change, whatever became of it. Its values are null once the member is erased. */
data class HeldChange(
    val sections: List<ChangeSection>,
    val status: MemberRevisionStatus,
    val proposedAt: Instant,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val values: MemberChangePayload?,
) {
    override fun toString(): String = "HeldChange(status=$status)"
}

/** A KYC review, whatever became of it. */
data class HeldKycReview(
    val dueOn: LocalDate,
    val status: KycReviewStatus,
    val completedOn: LocalDate?,
    val outcome: KycReviewOutcome?,
    val returnReason: String?,
    val openedAt: Instant,
) {
    override fun toString(): String = "HeldKycReview(status=$status)"
}

/** A suspension, lifting or reactivation asked for, whatever became of it. */
data class HeldStatusRequest(
    val kind: MemberStatusChangeKind,
    val status: MemberStatusRequestStatus,
    val reason: String,
    val requestedAt: Instant,
    val decidedAt: Instant?,
    val decisionReason: String?,
) {
    override fun toString(): String = "HeldStatusRequest(kind=$kind, status=$status)"
}

/** An exit, whatever became of it. The clearance's codes and the documents are elsewhere. */
data class HeldExit(
    val kind: String,
    val status: String,
    val noticeGivenOn: LocalDate,
    val effectiveOn: LocalDate,
    val previousStatus: String,
    val resolutionReference: String?,
    val withdrawalReason: String?,
    val requestedAt: Instant,
    val decidedAt: Instant?,
    val droppedCancellations: List<HeldDroppedCancellation> = emptyList(),
) {
    override fun toString(): String = "HeldExit(kind=$kind, status=$status)"
}

/** A cancellation of an exit that was rejected or taken back. */
data class HeldDroppedCancellation(
    val outcome: String,
    val reason: String?,
    val requestedAt: Instant,
    val rejectionReason: String?,
    val decidedAt: Instant,
) {
    override fun toString(): String = "HeldDroppedCancellation(outcome=$outcome)"
}

/** A request to agree to something, whatever became of it. */
data class HeldAcknowledgement(
    val purpose: AcknowledgementPurpose,
    val status: AcknowledgementStatus,
    val method: AcknowledgementMethod?,
    val requestedAt: Instant,
    val expiresAt: Instant,
    val decidedAt: Instant?,
)

/** A signing relation with [memberId], the other side of it. */
data class HeldSigning(
    val memberId: UUID,
    val role: String,
    val recordedAt: Instant,
    val endedAt: Instant?,
)

/**
 * What a change proposed for [memberId] says of this member as its signatory: their role on each
 * side, null where that side does not name them. Nothing else of the change is theirs.
 */
data class HeldSignatoryChange(
    val memberId: UUID,
    val status: MemberRevisionStatus,
    val proposedAt: Instant,
    val decidedAt: Instant?,
    val oldRole: String?,
    val newRole: String?,
) {
    override fun toString(): String = "HeldSignatoryChange(member=$memberId, status=$status)"
}

/** One change of status, with the reason stated for it, when one was. */
data class HeldStatusChange(
    val transition: String,
    val from: String,
    val to: String,
    val at: Instant,
    val reason: String? = null,
) {
    override fun toString(): String = "HeldStatusChange(transition=$transition)"
}

/** Every row held of a member, ended and replaced ones included. Personal data. */
data class HeldRecords(
    val facts: HeldMemberFacts,
    val identifiers: List<HeldIdentifier>,
    val verifications: List<HeldVerification>,
    val addresses: List<HeldAddress>,
    val relatedParties: List<HeldRelatedParty>,
    val employments: List<HeldEmployment>,
    val documents: List<HeldDocument>,
    /** Who signs for this member. */
    val signatories: List<HeldSigning>,
    /** Which members this one signs for. */
    val signatoryFor: List<HeldSigning>,
    val statusHistory: List<HeldStatusChange>,
    val changes: List<HeldChange> = emptyList(),
    /** What changes to other members say of this one's signing. */
    val signatoryChanges: List<HeldSignatoryChange> = emptyList(),
    val kycReviews: List<HeldKycReview> = emptyList(),
    val statusRequests: List<HeldStatusRequest> = emptyList(),
    val exits: List<HeldExit> = emptyList(),
    val acknowledgements: List<HeldAcknowledgement> = emptyList(),
) {
    override fun toString(): String = "HeldRecords([redacted])"
}

/**
 * The read an access request's export is made of. A table that holds anything of a member is read
 * here, or the export leaves it out.
 */
fun interface MemberExportStore {
    /** Every row held of the tenant's member [memberId], oldest first. */
    fun records(
        organisationId: UUID,
        memberId: UUID,
    ): HeldRecords
}
