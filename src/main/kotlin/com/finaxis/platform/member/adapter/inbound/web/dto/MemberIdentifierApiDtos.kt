package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.query.MemberIdentifierSet
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.VerificationStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val MAX_VALUE = 254
private const val MAX_IDENTIFIERS = 6

/** One identifier as a client states it. Personal data; the string form is redacted. */
data class MemberIdentifierRequest(
    @field:NotNull
    val identifierType: IdentifierType?,
    @field:NotBlank
    @field:Size(max = MAX_VALUE)
    val value: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-2030", type = "string")
    val expiresOn: LocalDate?,
) {
    /** The command form; validation has run. */
    fun toInput() =
        MemberIdentifierInput(
            type = checkNotNull(identifierType),
            value = checkNotNull(value),
            expiresOn = expiresOn,
        )

    override fun toString(): String = "MemberIdentifierRequest(type=$identifierType, [redacted])"
}

/** Request payload replacing a draft member's identifiers; one left out is removed. */
data class ReplaceMemberIdentifiersRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    @field:Size(max = MAX_IDENTIFIERS)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val identifiers: List<@Valid MemberIdentifierRequest>?,
)

/** One current identifier, in its normalised form, or masked as the set says. */
data class MemberIdentifierResponse(
    val id: UUID,
    val identifierType: IdentifierType,
    val value: String,
    val verificationStatus: VerificationStatus,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-2030", type = "string")
    val expiresOn: LocalDate?,
) {
    override fun toString(): String = "MemberIdentifierResponse(id=$id, [redacted])"
}

/** A member's current identifiers. */
data class MemberIdentifiersResponse(
    val memberId: UUID,
    val rowVersion: Long,
    @field:Schema(description = "True when each value shows only part of the identifier.")
    val masked: Boolean,
    val identifiers: List<MemberIdentifierResponse>,
)

/** The response of this set. */
fun MemberIdentifierSet.toResponse() =
    MemberIdentifiersResponse(
        memberId = memberId,
        rowVersion = rowVersion,
        masked = masked,
        identifiers =
            identifiers.map {
                MemberIdentifierResponse(
                    it.id,
                    it.type,
                    it.value,
                    it.verificationStatus,
                    it.expiresOn,
                )
            },
    )
