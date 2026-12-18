package com.finaxis.platform.lifecycle.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lifecycle.application.calendar.MarketHoliday
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Request payload for creating a market public holiday (#507, ADR 0060 Q7). */
data class CreateMarketHolidayRequest(
    @field:NotBlank
    @field:Pattern(regexp = "^[A-Z]{2}$")
    @field:Schema(example = "KE")
    val marketCode: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "25-12-2098", type = "string")
    val holidayDate: LocalDate?,
    @field:NotBlank
    @field:Size(max = 200)
    val name: String?,
    @field:NotBlank
    @field:Size(max = 500)
    val sourceCitation: String?,
)

/** Request payload for renaming an ACTIVE market public holiday. */
data class RenameMarketHolidayRequest(
    @field:NotBlank
    @field:Size(max = 200)
    val name: String?,
)

/** One market public holiday of the platform's calendar. */
data class MarketHolidayResponse(
    val id: UUID,
    val marketCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "25-12-2098", type = "string")
    val holidayDate: LocalDate,
    val name: String,
    val sourceCitation: String,
    val status: String,
    val createdAt: OffsetDateTime,
    val updatedAt: OffsetDateTime,
)

/** Request payload for proposing a tenant or branch closure (#507, ADR 0060 Q8). */
data class ProposeClosureRequest(
    @field:Schema(description = "The branch to close; omit for the whole tenant.")
    val branchId: UUID?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "24-12-2098", type = "string")
    val closureDate: LocalDate?,
    @field:NotBlank
    @field:Size(max = 500)
    val reason: String?,
)

/** Request payload carrying the reason of a reject or a cancel of a closure. */
data class ClosureReasonRequest(
    @field:NotBlank
    @field:Size(max = 500)
    val reason: String?,
)

/** One tenant or branch closure, with the record of its proposal and of its decision. */
data class ClosureResponse(
    val id: UUID,
    val branchId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "24-12-2098", type = "string")
    val closureDate: LocalDate,
    val reason: String,
    val status: String,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val cancelledBy: UUID?,
    val cancelledAt: OffsetDateTime?,
    val cancellationReason: String?,
)

/** The response of one market holiday, shared by the tenant and the platform routes. */
internal fun MarketHoliday.toResponse() =
    MarketHolidayResponse(
        id = id,
        marketCode = marketCode,
        holidayDate = holidayDate,
        name = name,
        sourceCitation = sourceCitation,
        status = status.name,
        createdAt = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC),
        updatedAt = OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC),
    )
