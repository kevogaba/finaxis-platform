package com.finaxis.platform.member.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.member.application.IdentityVerificationRecord
import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.FallbackReason
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

private const val MAX_NUMBER = 254

/** Request payload recording a check of an identifier. Personal data; redacted as a string. */
data class RecordIdentityVerificationRequest(
    @field:NotNull
    @field:Min(0)
    val rowVersion: Long?,
    @field:NotNull
    val outcome: VerificationOutcome?,
    @field:NotNull
    val documentSeen: DocumentSeen?,
    @field:Size(min = 1, max = MAX_NUMBER)
    @field:Schema(description = "The number as read from the document; required to verify.")
    val documentNumber: String?,
) {
    override fun toString(): String =
        "RecordIdentityVerificationRequest(outcome=$outcome, [redacted])"
}

/** One recorded check. It holds no identifier value. */
data class IdentityVerificationResponse(
    val id: UUID,
    val source: IdentityVerificationSource,
    val outcome: VerificationOutcome,
    val documentSeen: DocumentSeen?,
    val externalReference: String?,
    val fallbackReason: FallbackReason?,
    val verifiedBy: UUID,
    val verifiedAt: Instant,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
) : NamesPeople<IdentityVerificationResponse> {
    override fun personIds() = listOf(verifiedBy)

    override fun withPeople(people: List<ActorRefResponse>) = copy(people = people)
}

/** The response of this record. */
fun IdentityVerificationRecord.toResponse() =
    IdentityVerificationResponse(
        id = id,
        source = source,
        outcome = outcome,
        documentSeen = documentSeen,
        externalReference = externalReference,
        fallbackReason = fallbackReason,
        verifiedBy = verifiedBy,
        verifiedAt = verifiedAt,
    )
