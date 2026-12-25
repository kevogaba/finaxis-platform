package com.finaxis.platform.shares.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.shares.application.buildup.MemberBuildupArrears
import com.finaxis.platform.shares.domain.ShareBuildupMilestone
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/** A member behind with their compulsory shares. */
data class ShareBuildupArrearsResponse(
    val memberId: UUID,
    val memberNumber: String,
    val branchId: UUID,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val admittedOn: LocalDate,
    @field:Schema(
        description = "INITIAL is the part due from admission; FULL is the whole minimum.",
    )
    val milestone: ShareBuildupMilestone,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    val dueOn: LocalDate,
    val currencyCode: String,
    @field:Schema(example = "10000.00", description = "What the milestone asks for in all.")
    val required: String,
    @field:Schema(example = "4000.00")
    val paid: String,
    @field:Schema(example = "6000.00")
    val shortfall: String,
)

/** The response of one member behind, in [currencyCode]. */
internal fun MemberBuildupArrears.toResponse(currencyCode: String): ShareBuildupArrearsResponse =
    ShareBuildupArrearsResponse(
        memberId = memberId,
        memberNumber = memberNumber,
        branchId = branchId,
        admittedOn = admittedOn,
        milestone = arrears.milestone,
        dueOn = arrears.dueOn,
        currencyCode = currencyCode,
        required = arrears.required.inCurrency(currencyCode),
        paid = arrears.paid.inCurrency(currencyCode),
        shortfall = arrears.shortfall.inCurrency(currencyCode),
    )
