package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.account.ContributionArrears
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/** A member behind with their monthly deposits. */
data class ContributionArrearsResponse(
    val memberId: UUID,
    val memberNumber: String,
    val branchId: UUID,
    val currencyCode: String,
    @field:Schema(example = "3000.00", description = "What is missing of the earlier months.")
    val overdue: String,
    @field:Schema(
        example = "4000.00",
        description = "`overdue` and what this month asks for, less what was paid towards it.",
    )
    val expected: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(
        example = DATE_EXAMPLE,
        type = "string",
        description = "The first day of the oldest month not paid in full.",
    )
    val overdueSince: LocalDate,
)

/** The response of one member behind, in [currencyCode]. */
internal fun ContributionArrears.toResponse(currencyCode: String) =
    ContributionArrearsResponse(
        memberId = memberId,
        memberNumber = memberNumber,
        branchId = homeBranchId,
        currencyCode = currencyCode,
        overdue = overdue.inCurrency(currencyCode),
        expected = expected.inCurrency(currencyCode),
        overdueSince = since,
    )
