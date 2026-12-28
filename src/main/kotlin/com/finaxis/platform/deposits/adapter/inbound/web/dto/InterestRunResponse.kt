package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.interest.InterestDay
import com.finaxis.platform.deposits.domain.InterestRunStatus
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/** One day's interest of a product in one branch. */
data class InterestRunResponse(
    val id: UUID,
    val branchId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(type = "string", example = "30-06-2026")
    val accruedOn: LocalDate,
    val status: InterestRunStatus,
    @field:Schema(description = "How many accounts the day was worked out for.")
    val accounts: Int,
    @field:Schema(example = "1204.35", description = "What the day's journal posted.")
    val postedAmount: String,
    @field:Schema(
        example = "0.00",
        description = "What undone deposits had earned and the members had been paid already.",
    )
    val notTakenBackAmount: String,
    val currencyCode: String,
    @field:Schema(description = "Absent when the day came to less than one minor unit.")
    val journalEntryId: UUID?,
) {
    override fun toString(): String = "InterestRunResponse(id=$id)"
}

/** The response of one day. */
internal fun InterestDay.toResponse() =
    InterestRunResponse(
        id = id,
        branchId = branchId,
        accruedOn = accruedOn,
        status = status,
        accounts = accounts,
        postedAmount = posted.inCurrency(currencyCode),
        notTakenBackAmount = notTakenBack.inCurrency(currencyCode),
        currencyCode = currencyCode,
        journalEntryId = journalEntryId,
    )
