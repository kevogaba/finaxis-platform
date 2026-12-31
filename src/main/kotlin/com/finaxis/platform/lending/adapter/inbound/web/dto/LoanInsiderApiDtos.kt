package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.insider.InsiderEnd
import com.finaxis.platform.lending.application.insider.InsiderTerms
import com.finaxis.platform.lending.application.insider.LoanInsider
import com.finaxis.platform.lending.domain.InsiderCapacity
import com.finaxis.platform.lending.domain.InsiderRelationship
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** A member who is an insider, and why. */
data class ProposeLoanInsiderRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotNull
    val capacity: InsiderCapacity?,
    @field:Schema(description = "The insider they are related to; exactly for RELATED.")
    val relatedToMemberId: UUID?,
    @field:Schema(description = "How they are related; exactly for RELATED.")
    val relationship: InsiderRelationship?,
    @field:Schema(description = "The member's own staff login, if they have one.")
    val userAccountId: UUID?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string", description = "It may have passed.")
    val effectiveFrom: LocalDate?,
) {
    internal fun toTerms() =
        InsiderTerms(
            memberId = checkNotNull(memberId),
            capacity = checkNotNull(capacity),
            relatedToMemberId = relatedToMemberId,
            relationship = relationship,
            userAccountId = userAccountId,
            effectiveFrom = checkNotNull(effectiveFrom),
        )
}

/** The last day an entry counts. */
data class EndLoanInsiderRequest(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val endsOn: LocalDate?,
)

/** That an entry ends; it counts as before until somebody agreed. */
data class InsiderEndResponse(
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val endsOn: LocalDate,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val agreedBy: UUID?,
    val agreedAt: OffsetDateTime?,
    @field:Schema(description = "Whether the person who asked for it agreed to it themselves.")
    val selfApproved: Boolean,
)

/** An entry of the insider register. */
data class LoanInsiderResponse(
    val id: UUID,
    val memberId: UUID,
    val capacity: InsiderCapacity,
    val relatedToMemberId: UUID?,
    val relationship: InsiderRelationship?,
    val userAccountId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    val decision: DecisionResponse,
    val end: InsiderEndResponse?,
    val rowVersion: Long,
)

internal fun LoanInsider.toResponse() =
    LoanInsiderResponse(
        id = id,
        memberId = terms.memberId,
        capacity = terms.capacity,
        relatedToMemberId = terms.relatedToMemberId,
        relationship = terms.relationship,
        userAccountId = terms.userAccountId,
        effectiveFrom = terms.effectiveFrom,
        decision = decision.toResponse(),
        end = end?.toResponse(),
        rowVersion = rowVersion,
    )

private fun InsiderEnd.toResponse() =
    InsiderEndResponse(
        endsOn = endsOn,
        proposedBy = proposedBy,
        proposedAt = proposedAt.atUtc(),
        agreedBy = agreedBy,
        agreedAt = agreedAt?.atUtc(),
        selfApproved = selfApproved,
    )
