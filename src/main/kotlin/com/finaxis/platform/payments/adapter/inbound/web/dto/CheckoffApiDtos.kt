package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.payments.application.checkoff.CheckoffCycle
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffExclusion
import com.finaxis.platform.payments.domain.CheckoffFailure
import com.finaxis.platform.payments.domain.CheckoffLine
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The month of an employer to open. */
data class OpenCheckoffCycleRequest(
    @field:NotNull
    val employerId: UUID?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "01-01-2027", description = "The first day of the month.")
    val period: LocalDate?,
)

/** How the schedule file is laid out. */
data class RequestCheckoffScheduleRequest(
    @field:NotNull
    @field:Schema(description = "An ACTIVE file profile of the kind CHECKOFF_SCHEDULE.")
    val scheduleProfileId: UUID?,
)

/** A schedule that was built. */
data class CheckoffScheduleResponse(
    @field:Schema(description = "SHA-256 of its lines: the same obligations give the same one.")
    val digest: String,
    @field:Schema(description = "The people in the file, one line each.")
    val lineCount: Int,
    @field:Schema(description = "The people left out of it.")
    val excludedCount: Int,
    @field:Schema(example = "125000.00")
    val expectedAmount: String,
    val scheduledAt: OffsetDateTime,
)

/** What one employer is asked to deduct in one month. */
data class CheckoffCycleResponse(
    val id: UUID,
    val employerId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val period: LocalDate,
    val currencyCode: String,
    @field:Schema(description = "BUILDING until the schedule that was asked for is there.")
    val status: CheckoffCycleStatus,
    val scheduleProfileId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "The date whose obligations and staff the schedule states.")
    val scheduleAsOf: LocalDate?,
    @field:Schema(description = "Why the last schedule asked for could not be built.")
    val failureCode: CheckoffFailure?,
    val schedule: CheckoffScheduleResponse?,
    val openedBy: UUID?,
    val openedAt: OffsetDateTime,
    val closedAt: OffsetDateTime?,
    val rowVersion: Long,
)

/** What a member should pay to one obligation, or why they are not in the file. */
data class CheckoffLineResponse(
    val memberId: UUID,
    val obligationType: ObligationType?,
    val obligationReference: String?,
    @field:Schema(example = "2500.00")
    val expectedAmount: String,
    @field:Schema(description = "The part of it that was payable before.", example = "0.00")
    val overdueAmount: String,
    val excludedReason: CheckoffExclusion?,
)

/** The cycle as the API shows it. */
internal fun CheckoffCycle.toResponse() =
    CheckoffCycleResponse(
        id = id,
        employerId = employerId,
        period = period,
        currencyCode = currencyCode,
        status = status,
        scheduleProfileId = request?.fileProfileId,
        scheduleAsOf = request?.asOf,
        failureCode = request?.failure,
        schedule =
            schedule?.let {
                CheckoffScheduleResponse(
                    digest = it.digest,
                    lineCount = it.lineCount,
                    excludedCount = it.excludedCount,
                    expectedAmount = it.expectedAmount.inCurrency(currencyCode),
                    scheduledAt = it.scheduledAt.atOffset(ZoneOffset.UTC),
                )
            },
        openedBy = openedBy,
        openedAt = openedAt.atOffset(ZoneOffset.UTC),
        closedAt = closedAt?.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

/** The line, its amounts in [currencyCode]. */
internal fun CheckoffLine.toResponse(currencyCode: String) =
    CheckoffLineResponse(
        memberId = memberId,
        obligationType = expectation?.type,
        obligationReference = expectation?.reference,
        expectedAmount = (expectation?.amount ?: BigDecimal.ZERO).inCurrency(currencyCode),
        overdueAmount = (expectation?.overdue ?: BigDecimal.ZERO).inCurrency(currencyCode),
        excludedReason = exclusion,
    )
