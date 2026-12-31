package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.capital.CoreCapitalFigure
import com.finaxis.platform.lending.application.capital.CoreCapitalTerms
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.util.UUID

/** The core capital on a day. */
data class ProposeCoreCapitalRequest(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val asOf: LocalDate?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "25000000.00", description = "In the functional currency.")
    val amount: String?,
    @field:NotNull
    @field:Schema(
        example = "Audited accounts of 2026",
        description = "Where the figure comes from: 1 to 500 characters.",
    )
    val sourceNote: String?,
) {
    internal fun toTerms() =
        CoreCapitalTerms(
            asOf = checkNotNull(asOf),
            amount = checkNotNull(amount).toBigDecimal(),
            sourceNote = checkNotNull(sourceNote),
        )
}

/** A core capital figure. */
data class CoreCapitalFigureResponse(
    val id: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val asOf: LocalDate,
    @field:Schema(example = "25000000.00")
    val amount: String,
    val currencyCode: String,
    val sourceNote: String,
    val decision: DecisionResponse,
    val rowVersion: Long,
)

internal fun CoreCapitalFigure.toResponse() =
    CoreCapitalFigureResponse(
        id = id,
        asOf = terms.asOf,
        amount = terms.amount.inCurrency(currencyCode),
        currencyCode = currencyCode,
        sourceNote = terms.sourceNote,
        decision = decision.toResponse(),
        rowVersion = rowVersion,
    )
