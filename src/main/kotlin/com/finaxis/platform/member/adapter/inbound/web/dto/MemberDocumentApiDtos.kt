package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.application.MemberDocumentChange
import com.finaxis.platform.member.application.query.MemberDocumentSet
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The expiry date and payment reference a document is to hold. */
data class UpdateMemberDocumentRequest(
    /** The member's version, not the document's. */
    @field:NotNull @field:Min(0)
    val rowVersion: Long?,
    @field:Schema(type = "string", description = "dd-MM-yyyy; omitted or null clears it")
    val expiresOn: LocalDate? = null,
    /** A proof of payment only; omitted or null clears it. */
    @field:Size(max = 100)
    val paymentReference: String? = null,
) {
    override fun toString(): String = "UpdateMemberDocumentRequest([redacted])"
}

/** The version of the member a document is removed from. */
data class RemoveMemberDocumentRequest(
    @field:NotNull @field:Min(0)
    val rowVersion: Long?,
)

/** The answer of a document mutation: ids, status and version only (ADR 0062 P11). */
data class MemberDocumentMutationResponse(
    val id: UUID,
    val status: MemberStatus,
    val rowVersion: Long,
    val documentId: UUID,
)

/** One current document's metadata. The file is read from its content route. */
data class MemberDocumentResponse(
    val id: UUID,
    val documentType: MemberDocumentType,
    val paymentReference: String?,
    @field:Schema(description = "True when a payment reference is recorded but not shown to you.")
    val paymentReferenceWithheld: Boolean,
    @field:Schema(type = "string", description = "dd-MM-yyyy")
    val expiresOn: LocalDate?,
    val uploadedAt: Instant,
    val uploadedBy: UUID?,
    @field:Schema(example = "application/pdf")
    val contentType: String?,
    val sizeBytes: Long?,
    @field:Schema(description = "Whether you may open the file now.")
    val mayOpen: Boolean,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberDocumentResponse> {
    override fun personIds() = listOf(uploadedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** A member's current documents and the version a change to them must name. */
data class MemberDocumentsResponse(
    val memberId: UUID,
    val rowVersion: Long,
    val documents: List<MemberDocumentResponse>,
)

/** The mutation answer of this change. */
fun MemberDocumentChange.toResponse() =
    MemberDocumentMutationResponse(member.id, member.status, member.rowVersion, documentId)

/** The list of these documents. */
fun MemberDocumentSet.toResponse() =
    MemberDocumentsResponse(
        memberId = memberId,
        rowVersion = rowVersion,
        documents =
            documents.map {
                MemberDocumentResponse(
                    id = it.document.id,
                    documentType = it.document.type,
                    paymentReference = it.document.paymentReference,
                    paymentReferenceWithheld = it.referenceWithheld,
                    expiresOn = it.document.expiresOn,
                    uploadedAt = it.document.createdAt,
                    uploadedBy = it.document.createdBy,
                    contentType = it.file?.contentType,
                    sizeBytes = it.file?.sizeBytes,
                    mayOpen = it.mayOpen,
                )
            },
    )
