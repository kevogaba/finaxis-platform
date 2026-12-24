package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.query.MemberEmploymentSet
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val MAX_PAYROLL = 60
private const val MAX_EMPLOYMENTS = 20
private const val FROM_EXAMPLE = "01-01-2020"

/** One employment as a client states it. The payroll number is personal data. */
data class MemberEmploymentRequest(
    @field:NotNull
    val employerId: UUID?,
    @field:Size(min = 1, max = MAX_PAYROLL)
    val payrollNumber: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = FROM_EXAMPLE, type = "string")
    val fromDate: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-12-2025", type = "string")
    val toDate: LocalDate?,
) {
    /** The command form; validation has run. */
    fun toInput() =
        MemberEmploymentInput(
            employerId = checkNotNull(employerId),
            payrollNumber = payrollNumber,
            fromDate = checkNotNull(fromDate),
            toDate = toDate,
        )

    override fun toString(): String = "MemberEmploymentRequest(employerId=$employerId, [redacted])"
}

/** Request payload replacing a draft member's employments; one left out is removed. */
data class ReplaceMemberEmploymentsRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    @field:Size(max = MAX_EMPLOYMENTS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val employments: List<@Valid MemberEmploymentRequest>?,
)

/** One current employment; the payroll number is masked as the set says. */
data class MemberEmploymentResponse(
    val id: UUID,
    val employerId: UUID,
    val employerCode: String,
    val employerName: String,
    val payrollNumber: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = FROM_EXAMPLE, type = "string")
    val fromDate: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-12-2025", type = "string")
    val toDate: LocalDate?,
) {
    override fun toString(): String = "MemberEmploymentResponse(id=$id, [redacted])"
}

/** A member's current employments. */
data class MemberEmploymentsResponse(
    val memberId: UUID,
    val rowVersion: Long,
    @field:Schema(description = "True when each payroll number shows only its last characters.")
    val masked: Boolean,
    val employments: List<MemberEmploymentResponse>,
)

/** The response of this set. */
fun MemberEmploymentSet.toResponse() =
    MemberEmploymentsResponse(
        memberId = memberId,
        rowVersion = rowVersion,
        masked = masked,
        employments =
            employments.map {
                MemberEmploymentResponse(
                    it.id,
                    it.employerId,
                    it.employerCode,
                    it.employerName,
                    it.payrollNumber,
                    it.fromDate,
                    it.toDate,
                )
            },
    )
