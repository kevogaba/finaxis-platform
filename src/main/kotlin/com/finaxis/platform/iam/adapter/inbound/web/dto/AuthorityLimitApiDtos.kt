package com.finaxis.platform.iam.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.iam.application.authority.AuthorityLimit
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The decimal string a limit amount takes: up to seventeen integer digits and six decimals, the
 * `NUMERIC(23, 6)` the limit is stored in (ADR 0060 decision D of #508, as the balance-watch
 * threshold). A minus sign is refused here; the service refuses a negative amount too.
 */
private const val AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"
private const val DATE_EXAMPLE = "25-12-2098"

/**
 * Request payload for proposing an authority limit (#508, ADR 0060 Q11). A `ROLE` limit names
 * [roleId] and a `USER` limit [userId]; the service refuses a body that names both or neither.
 * [maxAmount] is a decimal string in the tenant's functional currency, and [effectiveTo] is
 * optional.
 */
data class ProposeAuthorityLimitRequest(
    @field:NotNull
    @field:Schema(description = "Whose limit this is: ROLE, or USER (which replaces the roles).")
    val subjectType: AuthoritySubjectType?,
    @field:Schema(description = "The role of a ROLE limit; absent for a USER limit.")
    val roleId: UUID?,
    @field:Schema(description = "The user of a USER limit; absent for a ROLE limit.")
    val userId: UUID?,
    @field:NotNull
    @field:Schema(description = "The act the limit governs, for example JOURNAL_APPROVE.")
    val operationClass: AuthorityOperationClass?,
    @field:NotNull
    @field:Pattern(regexp = "^[A-Z]{3}$")
    @field:Schema(example = "KES", description = "The tenant's functional currency.")
    val currencyCode: String?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "250000.000000", type = "string")
    val maxAmount: String?,
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate?,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
)

/** Request payload carrying the reason of a rejection; the service requires and bounds it. */
data class AuthorityLimitReasonRequest(
    @field:Schema(description = "Why the proposal is rejected: 1 to 500 characters.")
    val reason: String?,
)

/**
 * One authority limit as the API shows it (#508). The organisation is the caller's own and is
 * left out. The amount is the stored value at its scale of six decimals, not the request's
 * string: a proposed `250000.5` is returned as `250000.500000`.
 */
data class AuthorityLimitResponse(
    val id: UUID,
    val subjectType: String,
    val roleId: UUID?,
    val userId: UUID?,
    val operationClass: String,
    val currencyCode: String,
    @field:Schema(
        type = "string",
        example = "250000.500000",
        description = "The stored amount at six decimals, whatever scale was requested.",
    )
    val maxAmount: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
    val status: String,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** The response of one authority limit. */
internal fun AuthorityLimit.toResponse() =
    AuthorityLimitResponse(
        id = id,
        subjectType = subjectType.name,
        roleId = roleId,
        userId = userId,
        operationClass = operationClass.name,
        currencyCode = currencyCode,
        maxAmount = maxAmount.toPlainString(),
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        status = status.name,
        proposedBy = proposedBy,
        proposedAt = OffsetDateTime.ofInstant(proposedAt, ZoneOffset.UTC),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
        decisionReason = decisionReason,
        rowVersion = rowVersion,
    )
