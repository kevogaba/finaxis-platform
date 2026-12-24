package com.finaxis.platform.member.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.member.application.query.MemberRelatedPartySet
import com.finaxis.platform.member.domain.IdentificationType
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelationKind
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.PastOrPresent
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val NOT_BLANK = "(?s).*\\S.*"
private const val PERCENT = "^\\d{1,3}(\\.\\d{1,6})?$"
private const val NAME = 200
private const val RELATIONSHIP = 60
private const val NUMBER = 40
private const val MAX_PARTIES = 20

/** One next of kin, nominee or beneficiary as a client states them. The string form is redacted. */
data class MemberRelatedPartyRequest(
    @field:NotNull
    val relationKind: RelationKind?,
    @field:NotBlank
    @field:Size(max = NAME)
    val fullName: String?,
    @field:NotBlank
    @field:Size(max = RELATIONSHIP)
    val relationship: String?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    @field:Schema(description = "A phone number, email address or postal address.")
    val contact: String?,
    @field:Pattern(regexp = PERCENT)
    @field:Schema(description = "A nominee's share, as a decimal string.", example = "33.34")
    val allocationPercent: String?,
    @field:PastOrPresent
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-2015", type = "string")
    val dateOfBirth: LocalDate?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    val guardianName: String?,
    @field:Size(max = NAME)
    @field:Pattern(regexp = NOT_BLANK)
    val guardianContact: String?,
    val identificationType: IdentificationType?,
    @field:Size(max = NUMBER)
    @field:Pattern(regexp = NOT_BLANK)
    val identificationNumber: String?,
) {
    /** The command form; validation has run. */
    fun toParty() =
        RelatedParty(
            kind = checkNotNull(relationKind),
            fullName = checkNotNull(fullName),
            relationship = checkNotNull(relationship),
            contact = contact,
            allocationPercent = allocationPercent?.let(::BigDecimal),
            dateOfBirth = dateOfBirth,
            guardianName = guardianName,
            guardianContact = guardianContact,
            identificationType = identificationType,
            identificationNumber = identificationNumber,
        )

    override fun toString(): String = "MemberRelatedPartyRequest(kind=$relationKind, [redacted])"
}

/** Request payload replacing a draft member's related parties; one left out is removed. */
data class ReplaceMemberRelatedPartiesRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    @field:Size(max = MAX_PARTIES)
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val relatedParties: List<@Valid MemberRelatedPartyRequest>?,
)

/** One current related party; contacts and the identification number may be masked. */
data class MemberRelatedPartyResponse(
    val id: UUID,
    val relationKind: RelationKind,
    val fullName: String,
    val relationship: String,
    val contact: String?,
    val allocationPercent: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = "31-01-2015", type = "string")
    val dateOfBirth: LocalDate?,
    val guardianName: String?,
    val guardianContact: String?,
    val identificationType: IdentificationType?,
    val identificationNumber: String?,
) {
    override fun toString(): String = "MemberRelatedPartyResponse(id=$id, [redacted])"
}

/** A member's current related parties. */
data class MemberRelatedPartiesResponse(
    val memberId: UUID,
    val rowVersion: Long,
    @field:Schema(
        description = "True when contacts and identification numbers show only part of each.",
    )
    val masked: Boolean,
    val relatedParties: List<MemberRelatedPartyResponse>,
)

/** The response of this set. */
fun MemberRelatedPartySet.toResponse() =
    MemberRelatedPartiesResponse(
        memberId = memberId,
        rowVersion = rowVersion,
        masked = masked,
        relatedParties =
            parties.map { (id, party) ->
                MemberRelatedPartyResponse(
                    id = id,
                    relationKind = party.kind,
                    fullName = party.fullName,
                    relationship = party.relationship,
                    contact = party.contact,
                    allocationPercent = party.allocationPercent?.toPlainString(),
                    dateOfBirth = party.dateOfBirth,
                    guardianName = party.guardianName,
                    guardianContact = party.guardianContact,
                    identificationType = party.identificationType,
                    identificationNumber = party.identificationNumber,
                )
            },
    )
