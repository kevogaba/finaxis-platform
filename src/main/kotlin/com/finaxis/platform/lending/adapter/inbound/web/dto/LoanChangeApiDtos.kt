package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.change.AppliedLoanChange
import com.finaxis.platform.lending.application.change.LoanRestructure
import com.finaxis.platform.lending.domain.LoanApplicationKind
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Give a loan the new schedule that was decided. */
data class ApplyLoanChangeRequest(
    @field:NotNull
    @field:Min(0)
    @field:Schema(description = "The version of the application you read.")
    val rowVersion: Long?,
)

/** What a new schedule did. */
data class AppliedLoanChangeResponse(
    val loanApplicationId: UUID,
    val status: LoanApplicationStatus,
    @field:Schema(description = "The version of the application now.")
    val rowVersion: Long,
    val loanId: UUID,
    val change: LoanChangeResponse,
)

/** One time that a decision gave a loan another schedule. */
data class LoanChangeResponse(
    val id: UUID,
    val kind: LoanApplicationKind,
    @field:Schema(description = "The application that was decided.")
    val loanApplicationId: UUID,
    @field:Schema(description = "The schedule it replaced, which stays readable.")
    val fromScheduleVersion: Int,
    val toScheduleVersion: Int,
    @field:Schema(description = "How late the loan was the moment before.")
    val daysPastDueBefore: Int,
    @field:Schema(description = "What added interest and charges to the principal, if anything.")
    val capitalisedMovementId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val appliedOn: LocalDate,
    val appliedBy: UUID,
    val createdAt: OffsetDateTime,
)

internal fun ApplyLoanChangeRequest.toTarget(id: UUID) =
    LoanApplicationTarget(id, checkNotNull(rowVersion))

internal fun AppliedLoanChange.toResponse() =
    AppliedLoanChangeResponse(
        loanApplicationId = application.id,
        status = application.status,
        rowVersion = application.rowVersion,
        loanId = restructure.loanId,
        change = restructure.toResponse(),
    )

internal fun LoanRestructure.toResponse() =
    LoanChangeResponse(
        id = id,
        kind = kind,
        loanApplicationId = applicationId,
        fromScheduleVersion = versions.from,
        toScheduleVersion = versions.to,
        daysPastDueBefore = daysPastDueBefore,
        capitalisedMovementId = capitalisedMovementId,
        appliedOn = appliedOn,
        appliedBy = appliedBy,
        createdAt = createdAt.atUtc(),
    )
