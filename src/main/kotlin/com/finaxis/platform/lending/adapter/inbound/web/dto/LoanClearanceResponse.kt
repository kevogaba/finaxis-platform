package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.lending.application.repayment.LoanClearance
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/** What clears a loan today. */
data class LoanClearanceResponse(
    val loanId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(description = "The business date it holds for; interest is added every day.")
    val on: LocalDate,
    val currencyCode: String,
    @field:Schema(description = "What is owed, with the interest earned up to yesterday.")
    val owed: LoanPartsResponse,
    @field:Schema(description = "What the product charges for clearing the loan early.")
    val charges: List<QuotedChargeResponse>,
    @field:Schema(description = "Paying this closes the loan.")
    val total: String,
)

internal fun LoanClearance.toResponse(
    loanId: UUID,
    currencyCode: String,
) = LoanClearanceResponse(
    loanId = loanId,
    on = on,
    currencyCode = currencyCode,
    owed = owed.toResponse(currencyCode),
    charges = charges.map { it.toResponse(currencyCode) },
    total = total.inCurrency(currencyCode),
)
