package com.finaxis.platform.lifecycle.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lifecycle.application.dayend.EndOfDayOverride
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Asks to end the open business day although a check fails. */
data class RequestEndOfDayOverrideRequest(
    @field:NotBlank
    @field:Size(max = 500)
    val reason: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        description = "The date the day is to move to; the next day when omitted",
        example = "18-07-2026",
        type = "string",
    )
    val newBusinessDate: LocalDate? = null,
)

/** Refuses an override. */
data class RejectEndOfDayOverrideRequest(
    @field:NotBlank
    @field:Size(max = 500)
    val reason: String?,
)

/** An override of one business day. A mutation answers without the reasons; the reads show them. */
data class EndOfDayOverrideResponse(
    val id: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "18-07-2026", type = "string")
    val businessDate: LocalDate,
    @field:Schema(description = "The checks it covers: those that failed when it was asked")
    val failedChecks: List<String>,
    @field:Schema(allowableValues = ["PENDING", "APPROVED", "USED", "REJECTED", "WITHDRAWN"])
    val status: String,
    val requestReason: String?,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val selfApproved: Boolean,
    val usedAt: OffsetDateTime?,
) {
    /** The answer of a mutation, which an idempotency record keeps. */
    fun withoutReasons() = copy(requestReason = null, decisionReason = null)
}

/** The whole override, as a read shows it. */
fun EndOfDayOverride.toResponse() =
    EndOfDayOverrideResponse(
        id = id,
        businessDate = businessDate,
        failedChecks = failedChecks,
        status = status.name,
        requestReason = requestReason,
        proposedBy = proposedBy,
        proposedAt = proposedAt,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        decisionReason = decisionReason,
        selfApproved = selfApproved,
        usedAt = usedAt,
    )
