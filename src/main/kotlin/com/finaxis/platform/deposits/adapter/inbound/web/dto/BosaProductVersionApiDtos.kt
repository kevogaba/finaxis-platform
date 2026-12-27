package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonFormat
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.domain.DayCount
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.InterestPayment
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The whole terms of a new version of a member deposit product; the rate is declared yearly. */
data class ProposeBosaProductVersionRequest(
    @field:NotNull
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate?,
    @field:NotNull
    @field:Schema(description = "How a day's interest is taken from a yearly rate.")
    val dayCount: DayCount?,
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(
        example = "0.00",
        description = "The least balance that earns interest; zero when left out.",
    )
    val minimumInterestBalance: String?,
    @field:NotNull
    @field:Schema(
        description =
            "An APPROVED account mapping set that covers the product's events and maps " +
                "MEMBER_DEPOSITS to the member deposits control account.",
    )
    val mappingSetId: UUID?,
) {
    internal fun toTerms() =
        DepositTerms(
            effectiveFrom = checkNotNull(effectiveFrom),
            dayCount = checkNotNull(dayCount),
            interestPayment = InterestPayment.YEARLY,
            mappingSetId = checkNotNull(mappingSetId),
            minimumInterestBalance = minimumInterestBalance?.toBigDecimal() ?: BigDecimal.ZERO,
        )
}

/** One version of a member deposit product's terms; amounts are strings of [currencyCode]. */
data class BosaProductVersionResponse(
    val id: UUID,
    val bosaProductId: UUID,
    val versionNumber: Int,
    val status: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveFrom: LocalDate,
    @field:JsonFormat(pattern = "dd-MM-yyyy")
    @field:Schema(example = DATE_EXAMPLE, type = "string")
    val effectiveTo: LocalDate?,
    val currencyCode: String,
    val dayCount: DayCount,
    @field:Schema(example = "0.00")
    val minimumInterestBalance: String,
    val mappingSetId: UUID,
    val proposedBy: UUID,
    val proposedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
)

/** The response of one version. */
internal fun DepositProductVersion.toBosaResponse() =
    BosaProductVersionResponse(
        id = id,
        bosaProductId = depositProductId,
        versionNumber = versionNumber,
        status = status.name,
        effectiveFrom = terms.effectiveFrom,
        effectiveTo = effectiveTo,
        currencyCode = currencyCode,
        dayCount = terms.dayCount,
        minimumInterestBalance = terms.minimumInterestBalance.inCurrency(currencyCode),
        mappingSetId = terms.mappingSetId,
        proposedBy = proposedBy,
        proposedAt = proposedAt.atUtc(),
        decidedBy = decidedBy,
        decidedAt = decidedAt?.atUtc(),
        decisionReason = decisionReason,
        rowVersion = rowVersion,
    )
