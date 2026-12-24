package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberSignatoryInput
import com.finaxis.platform.member.application.SignedForMember
import com.finaxis.platform.member.application.query.MemberSignatorySet
import com.finaxis.platform.member.domain.MemberStatus
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.util.UUID

private const val ROLE = 60
private const val MAX_SIGNATORIES = 50

/** One signatory as a client states them. The string form holds no role. */
data class MemberSignatoryRequest(
    @field:NotNull
    val memberId: UUID?,
    @field:NotBlank
    @field:Size(max = ROLE)
    val role: String?,
) {
    /** The command form; validation has run. */
    fun toInput() = MemberSignatoryInput(checkNotNull(memberId), checkNotNull(role))

    override fun toString(): String = "MemberSignatoryRequest(member=$memberId)"
}

/** Request payload replacing a draft member's mandate rule and signatories. */
data class ReplaceMemberSignatoriesRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    val mandateRule: MandateRule?,
    @field:NotNull
    @field:Size(max = MAX_SIGNATORIES)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val signatories: List<@Valid MemberSignatoryRequest>?,
)

/** One current signatory. */
data class MemberSignatoryResponse(
    val memberId: UUID,
    val role: String,
    val status: MemberStatus,
    val countsTowardsMandate: Boolean,
    val memberNumber: String?,
    val displayName: String?,
)

/** A member's mandate and current signatories. */
data class MemberSignatoriesResponse(
    val memberId: UUID,
    val rowVersion: Long,
    val mandateRule: MandateRule?,
    val requiredSignatories: Int?,
    val countedSignatories: Int,
    val mandateSatisfied: Boolean,
    val signatories: List<MemberSignatoryResponse>,
)

/** The read answer of this set. */
fun MemberSignatorySet.toResponse() =
    MemberSignatoriesResponse(
        memberId = memberId,
        rowVersion = rowVersion,
        mandateRule = mandateRule,
        requiredSignatories = requiredSignatories,
        countedSignatories = countedSignatories,
        mandateSatisfied = mandateSatisfied,
        signatories =
            signatories.map {
                MemberSignatoryResponse(
                    it.signatoryMemberId,
                    it.role,
                    it.status,
                    it.countsTowardsMandate,
                    it.memberNumber,
                    it.displayName,
                )
            },
    )

/** A member someone signs for, with the role they hold. */
data class MemberMandateResponse(
    val memberId: UUID,
    val memberType: MemberType,
    val status: MemberStatus,
    val memberNumber: String?,
    val displayName: String,
    val mandateRule: MandateRule?,
    val role: String,
)

/** The response of one member signed for. */
internal fun SignedForMember.toResponse() =
    MemberMandateResponse(
        memberId,
        memberType,
        status,
        memberNumber,
        displayName,
        mandateRule,
        role,
    )
