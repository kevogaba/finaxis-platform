package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.appropriation.AppropriationInput
import com.finaxis.platform.accounting.application.appropriation.AppropriationLimits
import com.finaxis.platform.accounting.application.appropriation.AppropriationPolicy
import com.finaxis.platform.accounting.application.appropriation.AppropriationTransfer
import com.finaxis.platform.accounting.domain.AppropriationLine
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Zero or more, at most 17 integer and 6 fractional digits: `NUMERIC(23, 6)`. */
private const val AMOUNT_PATTERN = "^\\d{1,17}(\\.\\d{1,6})?$"

/** A surplus or, with a leading minus, a loss. */
private const val SURPLUS_PATTERN = "^-?\\d{1,17}(\\.\\d{1,6})?$"

/** One amount to an equity account other than the statutory reserve. */
data class AppropriationTransferRequest(
    @field:NotNull
    val glAccountId: UUID? = null,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(type = "string", example = "500.00")
    val amount: String? = null,
)

/**
 * Request payload that prepares a draft. The year is named by its end date; the statutory reserve
 * line is an amount and its account is the designated one.
 */
data class CreateSurplusAppropriationRequest(
    @field:NotNull
    val yearEndDate: LocalDate? = null,
    @field:NotNull
    val agmDate: LocalDate? = null,
    @field:NotNull
    val postingDate: LocalDate? = null,
    @field:NotNull
    val surplusSource: SurplusSource? = null,
    @field:Pattern(regexp = SURPLUS_PATTERN)
    @field:Schema(type = "string", nullable = true, description = "Only for DECLARED.")
    val declaredNetSurplus: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(type = "string", example = "1000.00", nullable = true)
    val statutoryReserveAmount: String? = null,
    @field:Size(max = AppropriationPolicy.MAX_TRANSFERS)
    val transfers: List<@Valid AppropriationTransferRequest> = emptyList(),
    @field:Valid
    @field:Schema(description = "The most the members' dividend may take, and its reserve.")
    val dividend: AppropriationTransferRequest? = null,
    @field:Valid
    @field:Schema(
        description = "The most the interest on members' deposits may take, and its reserve.",
    )
    val depositInterest: AppropriationTransferRequest? = null,
    val narrative: String? = null,
)

/** Request payload that replaces a draft whole. [rowVersion] is the version the maker read. */
data class AmendSurplusAppropriationRequest(
    @field:NotNull
    @field:PositiveOrZero
    val rowVersion: Long? = null,
    @field:NotNull
    val yearEndDate: LocalDate? = null,
    @field:NotNull
    val agmDate: LocalDate? = null,
    @field:NotNull
    val postingDate: LocalDate? = null,
    @field:NotNull
    val surplusSource: SurplusSource? = null,
    @field:Pattern(regexp = SURPLUS_PATTERN)
    @field:Schema(type = "string", nullable = true, description = "Only for DECLARED.")
    val declaredNetSurplus: String? = null,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(type = "string", example = "1000.00", nullable = true)
    val statutoryReserveAmount: String? = null,
    @field:Size(max = AppropriationPolicy.MAX_TRANSFERS)
    val transfers: List<@Valid AppropriationTransferRequest> = emptyList(),
    @field:Valid
    @field:Schema(description = "The most the members' dividend may take, and its reserve.")
    val dividend: AppropriationTransferRequest? = null,
    @field:Valid
    @field:Schema(
        description = "The most the interest on members' deposits may take, and its reserve.",
    )
    val depositInterest: AppropriationTransferRequest? = null,
    val narrative: String? = null,
)

/** Request payload of an act that may carry a reason; the service says which require one. */
data class AppropriationReasonRequest(
    val reason: String? = null,
    @field:Schema(description = READ_VERSION_NOTE)
    val rowVersion: Long? = null,
)

/** Request payload that reverses a posted appropriation. */
data class ReverseSurplusAppropriationRequest(
    val reason: String? = null,
    @field:Schema(
        nullable = true,
        example = "20-01-2027",
        description = "dd-MM-yyyy. Absent: the tenant's business date.",
    )
    val postingDate: LocalDate? = null,
)

/** One credit line of an appropriation. */
data class AppropriationLineResponse(
    val lineNumber: Int,
    val kind: AppropriationLineKind,
    val glAccountId: UUID,
    @field:Schema(type = "string", example = "1000.00")
    val amount: String,
    @field:Schema(description = "Its code; null on the answer of a write.")
    val accountCode: String? = null,
    @field:Schema(description = "Its present name; null on the answer of a write.")
    val accountName: String? = null,
)

/** What an appropriation is measured against before it is posted, as things stand now. */
data class AppropriationLimitsResponse(
    @field:Schema(type = "string", example = "20", nullable = true)
    val minimumPercent: String?,
    @field:Schema(
        type = "string",
        example = "1000.00",
        nullable = true,
        description = "The least the statutory reserve must take; null when the pack sets none.",
    )
    val minimumReserve: String?,
    @field:Schema(
        type = "string",
        example = "5000.00",
        nullable = true,
        description = "What retained earnings holds, the most all lines may take together.",
    )
    val retainedEarnings: String?,
)

/**
 * One appropriation. The lines are present on a detail read and on a write's answer, not in the
 * list; the journal its approval posted is present on a detail read, and the answer of an approval
 * or a reversal has the one that act wrote. The minimum percentage
 * and the pack version are null until posted.
 */
data class SurplusAppropriationResponse(
    val id: UUID,
    val yearEndDate: LocalDate,
    val fiscalYearId: UUID?,
    val agmDate: LocalDate,
    val postingDate: LocalDate,
    val surplusSource: SurplusSource,
    @field:Schema(type = "string", example = "5000.00")
    val netSurplus: String,
    val functionalCurrencyCode: String,
    @field:Schema(type = "string", example = "20", nullable = true)
    val minimumPercent: String?,
    val packVersionId: UUID?,
    val narrative: String?,
    val status: AppropriationStatus,
    val statusReason: String?,
    val createdBy: UUID,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val postingRequestId: UUID?,
    val reversedBy: UUID?,
    val reversedAt: OffsetDateTime?,
    val reversalPostingRequestId: UUID?,
    val rowVersion: Long,
    val lines: List<AppropriationLineResponse>?,
    val journal: PostedJournalResponse?,
    @field:Schema(description = "Present on a detail read of a draft or a pending one.")
    val limits: AppropriationLimitsResponse? = null,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Projects an appropriation onto its public representation. */
fun SurplusAppropriation.toResponse(
    withLines: Boolean = true,
    journal: PostedJournalResponse? = null,
    people: Map<UUID, ActorRef>? = null,
    accounts: Map<UUID, GlAccountName> = emptyMap(),
    limits: AppropriationLimits? = null,
) = SurplusAppropriationResponse(
    id = id,
    yearEndDate = yearEndDate,
    fiscalYearId = fiscalYearId,
    agmDate = agmDate,
    postingDate = postingDate,
    surplusSource = surplusSource,
    netSurplus = netSurplus.toPlainString(),
    functionalCurrencyCode = functionalCurrencyCode,
    minimumPercent = minimumPercent?.stripTrailingZeros()?.toPlainString(),
    packVersionId = packVersionId,
    narrative = narrative,
    status = status,
    statusReason = statusReason,
    createdBy = createdBy,
    submittedBy = submittedBy,
    submittedAt = submittedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
    decidedBy = decidedBy,
    decidedAt = decidedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
    postingRequestId = postingRequestId,
    reversedBy = reversedBy,
    reversedAt = reversedAt?.let { OffsetDateTime.ofInstant(it, ZoneOffset.UTC) },
    reversalPostingRequestId = reversalPostingRequestId,
    rowVersion = rowVersion,
    lines = lines.takeIf { withLines }?.map { it.toResponse(accounts) },
    journal = journal,
    limits = limits?.toResponse(),
    people = people?.namesOf(personIds()),
)

/** Whom this record names by id. */
internal fun SurplusAppropriation.personIds() =
    listOf(createdBy, submittedBy, decidedBy, reversedBy)

private fun AppropriationLimits.toResponse() =
    AppropriationLimitsResponse(
        minimumPercent = minimumPercent?.stripTrailingZeros()?.toPlainString(),
        minimumReserve = minimumReserve?.toPlainString(),
        retainedEarnings = retainedEarnings?.toPlainString(),
    )

private fun AppropriationLine.toResponse(accounts: Map<UUID, GlAccountName>) =
    AppropriationLineResponse(
        lineNumber = lineNumber,
        kind = kind,
        glAccountId = accountId,
        amount = amount.toPlainString(),
        accountCode = accounts[accountId]?.code,
        accountName = accounts[accountId]?.name,
    )

/** The application input of a new draft. */
fun CreateSurplusAppropriationRequest.toInput(): AppropriationInput =
    AppropriationInput(
        yearEndDate = requireNotNull(yearEndDate),
        agmDate = requireNotNull(agmDate),
        postingDate = requireNotNull(postingDate),
        surplusSource = requireNotNull(surplusSource),
        declaredNetSurplus = declaredNetSurplus?.let(::BigDecimal),
        statutoryReserveAmount = statutoryReserveAmount?.let(::BigDecimal),
        transfers = transfers.map { it.toTransfer() },
        dividend = dividend?.toTransfer(),
        depositInterest = depositInterest?.toTransfer(),
        narrative = narrative,
    )

/** The application input of a replacement. */
fun AmendSurplusAppropriationRequest.toInput(): AppropriationInput =
    AppropriationInput(
        yearEndDate = requireNotNull(yearEndDate),
        agmDate = requireNotNull(agmDate),
        postingDate = requireNotNull(postingDate),
        surplusSource = requireNotNull(surplusSource),
        declaredNetSurplus = declaredNetSurplus?.let(::BigDecimal),
        statutoryReserveAmount = statutoryReserveAmount?.let(::BigDecimal),
        transfers = transfers.map { it.toTransfer() },
        dividend = dividend?.toTransfer(),
        depositInterest = depositInterest?.toTransfer(),
        narrative = narrative,
    )

private fun AppropriationTransferRequest.toTransfer() =
    AppropriationTransfer(requireNotNull(glAccountId), BigDecimal(requireNotNull(amount)))
