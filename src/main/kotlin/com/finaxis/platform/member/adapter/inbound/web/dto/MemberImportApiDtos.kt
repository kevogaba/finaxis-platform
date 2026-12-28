package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.application.imports.MemberImportBatch
import com.finaxis.platform.member.application.query.MemberImportDetail
import com.finaxis.platform.member.domain.ImportBatchStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val REASON = 500

/** The version of the import an act was read at. */
data class MemberImportVersionRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
)

/** A rejection and why. The string form holds no reason. */
data class RejectMemberImportRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotBlank
    @field:Size(max = REASON)
    val reason: String?,
) {
    override fun toString(): String = "RejectMemberImportRequest([redacted])"
}

/** The answer of a mutation: id, status and version only. */
data class MemberImportMutationResponse(
    val id: UUID,
    val status: ImportBatchStatus,
    val rowVersion: Long,
)

/** One import and what its dry run counted. */
data class MemberImportResponse(
    val id: UUID,
    val status: ImportBatchStatus,
    @field:Schema(description = "Lines that state something; 0 while validating.")
    val rowCount: Int,
    val memberCount: Int,
    val errorCount: Int,
    val warningCount: Int,
    @field:Schema(description = "Members with a warning, flagged for a KYC review.")
    val flaggedCount: Int,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    @field:Schema(description = "Why it was rejected.")
    val decisionReason: String?,
    @field:Schema(description = "When its members were written.")
    val appliedAt: OffsetDateTime?,
    @field:Schema(description = "Why a FAILED import wrote nothing.")
    val failureCode: String?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<MemberImportResponse> {
    override fun personIds() = listOf(proposedBy, decidedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)

    override fun toString(): String = "MemberImportResponse(id=$id, status=$status)"
}

/** One import with the numbers to judge its legacy member numbers by. */
data class MemberImportDetailResponse(
    val batch: MemberImportResponse,
    @field:Schema(
        description = "The highest counter value the file's member numbers stand for.",
    )
    val highestLegacyNumber: Long?,
    @field:Schema(description = "The number the society's counter gives next.")
    val nextMemberNumber: Long,
)

/** The mutation answer of this batch. */
fun MemberImportBatch.toMutationResponse() = MemberImportMutationResponse(id, status, rowVersion)

/** The list row of this batch. */
fun MemberImportBatch.toResponse() =
    MemberImportResponse(
        id = id,
        status = status,
        rowCount = rowCount,
        memberCount = memberCount,
        errorCount = outcome.errorCount,
        warningCount = outcome.warningCount,
        flaggedCount = outcome.flaggedCount,
        proposedBy = proposedBy,
        proposedAt = proposedAt.utc(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.utc(),
        decisionReason = decisionReason,
        appliedAt = appliedAt?.utc(),
        failureCode = failureCode,
        rowVersion = rowVersion,
    )

/** The detail of this import. */
fun MemberImportDetail.toResponse() =
    MemberImportDetailResponse(
        batch = batch.toResponse(),
        highestLegacyNumber = batch.outcome.highestLegacyNumber,
        nextMemberNumber = nextMemberNumber,
    )

private fun Instant.utc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)
