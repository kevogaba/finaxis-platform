package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.change.AmendedEmployment
import com.finaxis.platform.member.application.change.AmendedParty
import com.finaxis.platform.member.application.change.ChangeConfirmation
import com.finaxis.platform.member.application.change.IdentityValues
import com.finaxis.platform.member.application.change.KeptEntries
import com.finaxis.platform.member.application.change.MemberChangeDocumentResult
import com.finaxis.platform.member.application.change.MemberChangeProposal
import com.finaxis.platform.member.application.change.MemberRevision
import com.finaxis.platform.member.application.change.QueuedMemberRevision
import com.finaxis.platform.member.application.change.SignatoryValue
import com.finaxis.platform.member.application.change.SignatoryValues
import com.finaxis.platform.member.application.query.MemberChangeDetail
import com.finaxis.platform.member.application.query.ProposedDocument
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.IdentificationType
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberRevisionStatus
import com.finaxis.platform.member.domain.RelationKind
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val NOT_BLANK = "(?s).*\\S.*"
private const val LANGUAGE = "^[a-z]{2}$"
private const val LINE = 200
private const val REASON = 500
private const val MAX_IDENTIFIERS = 6
private const val MAX_PARTIES = 20
private const val MAX_EMPLOYMENTS = 20
private const val MAX_SIGNATORIES = 50
private const val MAX_CONFIRMATIONS = 5
private const val MAX_TYPED = 254
private const val KEPT =
    "The ids of current entries that stay as they are, without their values. An entry neither " +
        "kept nor stated is removed."

/** An individual's personal details, or an entity's name, as they are to be. */
data class MemberIdentityChangeRequest(
    @field:Valid
    @field:Schema(description = "Stated for an INDIVIDUAL only.")
    val person: MemberPersonRequest?,
    @field:Size(max = LINE)
    @field:Pattern(regexp = NOT_BLANK)
    @field:Schema(description = "The name of a JOINT, GROUP or CORPORATE member.")
    val name: String?,
) {
    override fun toString(): String = "MemberIdentityChangeRequest([redacted])"
}

/** The mandate rule and signatories as they are to be. */
data class MemberSignatoriesChangeRequest(
    @field:NotNull
    val mandateRule: MandateRule?,
    @field:NotNull
    @field:Size(max = MAX_SIGNATORIES)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val signatories: List<@Valid MemberSignatoryRequest>?,
)

/**
 * A related party the member holds, as they are to be. A `contact`, or a `guardian_contact` with
 * its `guardian_name`, or an `identification_number` with its unchanged `identification_type`,
 * stays as held when it is left out, so a value the proposer sees masked is not typed again.
 */
data class AmendedRelatedPartyRequest(
    @field:NotNull
    @field:Schema(description = "The current related party this changes.")
    val relatedPartyId: UUID?,
    @field:NotNull
    @field:Valid
    val party: MemberRelatedPartyRequest?,
)

/**
 * An employment the member holds, as it is to be. A `payroll_number` left out stays as held while
 * the employer is the same, so a number the proposer sees masked is not typed again.
 */
data class AmendedEmploymentRequest(
    @field:NotNull
    @field:Schema(description = "The current employment this changes.")
    val employmentId: UUID?,
    @field:NotNull
    @field:Valid
    val employment: MemberEmploymentRequest?,
    @field:Schema(
        description =
            "True to take the held payroll number off. A `payroll_number` that is stated is " +
                "recorded all the same.",
    )
    val removePayrollNumber: Boolean? = null,
)

/**
 * A proposed change. Each section stated replaces what the member holds there, but for the entries
 * it keeps by id; an omitted or null one is left alone. The string form holds no value.
 */
data class ProposeMemberChangeRequest(
    /** The member's version. */
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    val homeBranchId: UUID? = null,
    @field:Valid
    val identity: MemberIdentityChangeRequest? = null,
    @field:Size(max = 2)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val addresses: List<@Valid MemberAddressRequest>? = null,
    @field:Pattern(regexp = LANGUAGE)
    val preferredLanguage: String? = null,
    @field:Size(max = MAX_IDENTIFIERS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val identifiers: List<@Valid MemberIdentifierRequest>? = null,
    @field:Size(max = MAX_PARTIES)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val relatedParties: List<@Valid MemberRelatedPartyRequest>? = null,
    @field:Size(max = MAX_EMPLOYMENTS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val employments: List<@Valid MemberEmploymentRequest>? = null,
    @field:Size(max = MAX_IDENTIFIERS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:Schema(description = KEPT)
    val keptIdentifierIds: List<UUID>? = null,
    @field:Size(max = MAX_PARTIES)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:Schema(description = KEPT)
    val keptRelatedPartyIds: List<UUID>? = null,
    @field:Size(max = MAX_PARTIES)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:Schema(description = "The current related parties to change in place.")
    val amendedRelatedParties: List<@Valid AmendedRelatedPartyRequest>? = null,
    @field:Size(max = MAX_EMPLOYMENTS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:Schema(description = KEPT)
    val keptEmploymentIds: List<UUID>? = null,
    @field:Size(max = MAX_EMPLOYMENTS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:Schema(description = "The current employments to change in place.")
    val amendedEmployments: List<@Valid AmendedEmploymentRequest>? = null,
    @field:Valid
    val signatories: MemberSignatoriesChangeRequest? = null,
    @field:Schema(description = "True to attach files to the change after proposing it.")
    val documents: Boolean? = null,
) {
    /** The command form; validation has run. */
    fun toProposal() =
        MemberChangeProposal(
            homeBranchId = homeBranchId,
            identity = identity?.let { IdentityValues(it.name, it.person?.toPerson()) },
            addresses = addresses?.map { it.toAddress() },
            preferredLanguage = preferredLanguage,
            identifiers = identifiers?.map { it.toInput() },
            relatedParties = relatedParties?.map { it.toParty() },
            employments = employments?.map { it.toInput() },
            signatories =
                signatories?.let { stated ->
                    SignatoryValues(
                        stated.mandateRule,
                        checkNotNull(stated.signatories).map {
                            SignatoryValue(checkNotNull(it.memberId), checkNotNull(it.role))
                        },
                    )
                },
            documents = documents == true,
            kept =
                KeptEntries(
                    identifiers = keptIdentifierIds,
                    relatedParties = keptRelatedPartyIds,
                    amendedParties =
                        amendedRelatedParties?.map {
                            AmendedParty(
                                checkNotNull(it.relatedPartyId),
                                checkNotNull(it.party).toParty(),
                            )
                        },
                    employments = keptEmploymentIds,
                    amendedEmployments =
                        amendedEmployments?.map {
                            AmendedEmployment(
                                checkNotNull(it.employmentId),
                                checkNotNull(it.employment).toInput(),
                                it.removePayrollNumber == true,
                            )
                        },
                ),
        )

    override fun toString(): String = "ProposeMemberChangeRequest([redacted])"
}

/** The version of the change an act was read at. */
data class MemberChangeVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/** A rejection and why. The string form holds no reason. */
data class RejectMemberChangeRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
) {
    override fun toString(): String = "RejectMemberChangeRequest([redacted])"
}

/** The answer of a change mutation: ids, status and versions only (ADR 0062 P11). */
data class MemberChangeMutationResponse(
    val id: UUID,
    val memberId: UUID,
    val status: MemberRevisionStatus,
    val rowVersion: Long,
)

/** The answer of attaching or removing a file. */
data class MemberChangeDocumentMutationResponse(
    val id: UUID,
    val memberId: UUID,
    val status: MemberRevisionStatus,
    val rowVersion: Long,
    val documentId: UUID,
)

/** A change as the member's list shows it: no value and no reason. */
data class MemberChangeSummaryResponse(
    val id: UUID,
    val memberId: UUID,
    val sections: List<ChangeSection>,
    val status: MemberRevisionStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberChangeSummaryResponse> {
    override fun personIds() = listOf(proposedBy, decidedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** A change in the queue, with what names its member. */
data class QueuedMemberChangeResponse(
    val id: UUID,
    val memberId: UUID,
    val memberNumber: String?,
    val displayName: String,
    val sections: List<ChangeSection>,
    val status: MemberRevisionStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<QueuedMemberChangeResponse> {
    override fun personIds() = listOf(proposedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** One section: what the member held at proposal and what it is to be. */
data class ChangeSectionResponse<T>(
    val old: T,
    val new: T,
    @field:Schema(
        description =
            "The fields that differ where a section names them, such as `first_name`, " +
                "`physical.line1`, `national_id.value` or `mandate_rule`. A list entry also " +
                "says whether it changed.",
    )
    val changedFields: List<String>,
)

/**
 * The home branch before and after. A code and name are null for a branch the reader may not
 * view, and in the data-subject export.
 */
data class ChangeHomeBranchResponse(
    val old: UUID,
    val new: UUID,
    val changedFields: List<String>,
    val oldBranchCode: String?,
    val oldBranchName: String?,
    val newBranchCode: String?,
    val newBranchName: String?,
)

/** An individual's personal details, or an entity's name. */
data class ChangeIdentityResponse(
    val name: String?,
    val person: MemberPersonResponse?,
)

/** An address of one side of a change. */
data class ChangeAddressResponse(
    val address: MemberAddressResponse,
    val changed: Boolean,
)

/** An identifier of one side; the value may be masked. */
data class ChangeIdentifierResponse(
    val identifierType: IdentifierType,
    val value: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-2030", type = "string")
    val expiresOn: LocalDate?,
    val changed: Boolean,
) {
    override fun toString(): String = "ChangeIdentifierResponse(type=$identifierType, [redacted])"
}

/** A related party of one side; contacts and the identification number may be masked. */
data class ChangeRelatedPartyResponse(
    val relationKind: RelationKind,
    val fullName: String,
    val relationship: String,
    val contact: String?,
    val allocationPercent: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-2015", type = "string")
    val dateOfBirth: LocalDate?,
    val guardianName: String?,
    val guardianContact: String?,
    val identificationType: IdentificationType?,
    val identificationNumber: String?,
    val changed: Boolean,
) {
    override fun toString(): String = "ChangeRelatedPartyResponse([redacted])"
}

/** An employment of one side; the payroll number may be masked. */
data class ChangeEmploymentResponse(
    val employerId: UUID,
    val employerCode: String?,
    val employerName: String?,
    val payrollNumber: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "01-01-2020", type = "string")
    val fromDate: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-12-2025", type = "string")
    val toDate: LocalDate?,
    val changed: Boolean,
) {
    override fun toString(): String = "ChangeEmploymentResponse(employerId=$employerId, [redacted])"
}

/** A signatory of one side. */
data class ChangeSignatoryResponse(
    val memberId: UUID,
    val role: String,
    val changed: Boolean,
    @field:Schema(
        description = "Null when the signatory's home branch is not one the reader may view.",
    )
    val memberNumber: String?,
    val displayName: String?,
) {
    override fun toString(): String = "ChangeSignatoryResponse(memberId=$memberId, [redacted])"
}

/** A mandate of one side. */
data class ChangeMandateResponse(
    val mandateRule: MandateRule?,
    val signatories: List<ChangeSignatoryResponse>,
)

/** The sections of a change; a section not proposed is null, and documents are listed apart. */
data class MemberChangeSectionsResponse(
    val homeBranch: ChangeHomeBranchResponse?,
    val identity: ChangeSectionResponse<ChangeIdentityResponse>?,
    val addresses: ChangeSectionResponse<List<ChangeAddressResponse>>?,
    val language: ChangeSectionResponse<String>?,
    val identifiers: ChangeSectionResponse<List<ChangeIdentifierResponse>>?,
    val relatedParties: ChangeSectionResponse<List<ChangeRelatedPartyResponse>>?,
    val employments: ChangeSectionResponse<List<ChangeEmploymentResponse>>?,
    val signatories: ChangeSectionResponse<ChangeMandateResponse>?,
) {
    override fun toString(): String = "MemberChangeSectionsResponse([redacted])"
}

/** A current document a proposed file is to replace. */
data class ReplacedDocumentResponse(
    val id: UUID,
    val documentType: MemberDocumentType,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "dd-MM-yyyy")
    val expiresOn: LocalDate?,
    val uploadedAt: Instant,
)

/** A file proposed with a change. */
data class ChangeDocumentResponse(
    val id: UUID,
    val documentType: MemberDocumentType,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", description = "dd-MM-yyyy")
    val expiresOn: LocalDate?,
    val uploadedAt: Instant,
    @field:Schema(
        description =
            "The member's current documents this file replaces when the change is approved.",
    )
    val replaces: List<ReplacedDocumentResponse>,
)

/** One change in full. */
data class MemberChangeDetailResponse(
    val id: UUID,
    val memberId: UUID,
    val sections: List<ChangeSection>,
    val status: MemberRevisionStatus,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val rowVersion: Long,
    val decisionReason: String?,
    @field:Schema(description = "Null once the member's personal data is erased.")
    val values: MemberChangeSectionsResponse?,
    @field:Schema(description = "The files waiting with a pending change.")
    val documents: List<ChangeDocumentResponse>,
    @field:Schema(description = "What a pending change still needs; null once it is decided.")
    val readiness: UpkeepReadinessResponse?,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberChangeDetailResponse> {
    override fun personIds() = listOf(proposedBy, decidedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** The mutation answer of this change. */
fun MemberRevision.toMutationResponse() =
    MemberChangeMutationResponse(id, memberId, status, rowVersion)

/** The mutation answer of this file change. */
fun MemberChangeDocumentResult.toResponse() =
    MemberChangeDocumentMutationResponse(
        revision.id,
        revision.memberId,
        revision.status,
        revision.rowVersion,
        documentId,
    )

/** The list row of this change. */
fun MemberRevision.toSummaryResponse() =
    MemberChangeSummaryResponse(
        id,
        memberId,
        sections,
        status,
        proposedBy,
        proposedAt.utc(),
        decidedBy,
        decidedAt?.utc(),
        rowVersion,
    )

/** The queue row of this change. */
fun QueuedMemberRevision.toResponse() =
    QueuedMemberChangeResponse(
        revision.id,
        revision.memberId,
        memberNumber,
        displayName,
        revision.sections,
        revision.status,
        revision.proposedBy,
        revision.proposedAt.utc(),
        revision.rowVersion,
    )

/** The detail of this change. */
fun MemberChangeDetail.toResponse() =
    MemberChangeDetailResponse(
        id = revision.id,
        memberId = revision.memberId,
        sections = revision.sections,
        status = revision.status,
        proposedBy = revision.proposedBy,
        proposedAt = revision.proposedAt.utc(),
        decidedBy = revision.decidedBy,
        decidedAt = revision.decidedAt?.utc(),
        rowVersion = revision.rowVersion,
        decisionReason = revision.decisionReason,
        values = changes?.toResponse(names),
        documents = documents.map { it.toChangeResponse() },
        readiness = readiness?.toResponse(),
    )

private fun ProposedDocument.toChangeResponse() =
    ChangeDocumentResponse(
        document.id,
        document.type,
        document.expiresOn,
        document.createdAt,
        replaces.map { it.toReplacedResponse() },
    )

private fun MemberDocument.toReplacedResponse() =
    ReplacedDocumentResponse(id, type, expiresOn, createdAt)

private fun Instant.utc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

/** One number the approver reads from the document or the new phone. Personal data. */
data class MemberChangeConfirmationRequest(
    @field:NotNull
    val identifierType: IdentifierType?,
    @field:NotBlank
    @field:Size(max = MAX_TYPED)
    val value: String?,
) {
    override fun toString(): String =
        "MemberChangeConfirmationRequest(type=$identifierType, [redacted])"
}

/** An approval of a pending change. */
data class ApproveMemberChangeRequest(
    /** The change's version. */
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:Size(max = MAX_CONFIRMATIONS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:Schema(
        description =
            "One value for each national ID, passport, tax number, registration number and " +
                "phone the change writes.",
    )
    val confirmations: List<@Valid MemberChangeConfirmationRequest>? = null,
) {
    /** The command form; validation has run. */
    fun toConfirmations(): List<ChangeConfirmation> =
        confirmations.orEmpty().map {
            ChangeConfirmation(checkNotNull(it.identifierType), checkNotNull(it.value))
        }

    override fun toString(): String = "ApproveMemberChangeRequest([redacted])"
}
